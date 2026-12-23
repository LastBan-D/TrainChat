package dev.trainchat.proto

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.MessageSigner
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.transport.FrameChannel
import dev.trainchat.util.bestEffort
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

/** Кто собеседник: роль и отображаемое имя. */
data class DeviceInfo(
    val role: Role,
    val name: String,
    val media: MediaInfo? = null,
    val id: String = "",
    /**
     * Секрет установки; в список участников не публикуется.
     * Хост своё значение в `Hello` не отправляет (см. [Hello.authToken]).
     */
    val authToken: String = "",
    /** Публичный ключ подписи собеседника (X.509 DER, base64). */
    val signingKey: String = "",
)

enum class MessageSessionState {
    Idle,
    Handshaking,
    Ready,
    Failed,
    Closed,
}

class HandshakeException(message: String) : Exception(message)

/**
 * Рукопожатие и обмен сообщениями поверх [FrameChannel].
 *
 * Обе стороны симметрично шлют `Hello`, проверяют версию протокола и получают
 * `Welcome`-подобное подтверждение. После этого сессия готова к чату и
 * синхронизации, а `Ping` автоматически получает `Pong` с отметками времени.
 */
class MessageSession(
    private val channel: FrameChannel,
    private val local: DeviceInfo,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.nanoTime() },
    private val handshakeTimeout: Duration = 8.seconds,
    private val protocolVersion: Int = PROTOCOL_VERSION,
    private val workDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.IO,
    /** Ключ подписи установки; proof строится внутри из Hello. */
    private val identity: DeviceIdentity = SoftwareDeviceIdentity,
    /** Комната, к которой привязаны подписи. */
    private val roomId: String = "",
    /** Транскрипт handshake из SecureChannel: привязывает proof Hello к сессии. */
    private val channelBinding: ByteArray = ByteArray(0),
    /** Ожидаемый ключ хоста из QR (v5): несовпадение отклоняет подключение. */
    private val pinnedPeerSigningKey: String? = null,
) {
    private val channelBindingBase64: String =
        if (channelBinding.isEmpty()) "" else java.util.Base64.getEncoder().encodeToString(channelBinding)

    private val _state = MutableStateFlow(MessageSessionState.Idle)
    val state: StateFlow<MessageSessionState> = _state.asStateFlow()

    private val _peer = MutableStateFlow<DeviceInfo?>(null)
    val peer: StateFlow<DeviceInfo?> = _peer.asStateFlow()

    /** Причина штатного закрытия собеседником; null — обычный обрыв. */
    private val _peerClosed = MutableStateFlow<CloseReason?>(null)
    val peerClosed: StateFlow<CloseReason?> = _peerClosed.asStateFlow()

    private val _welcomeReceived = MutableStateFlow(false)
    val welcomeReceived: StateFlow<Boolean> = _welcomeReceived.asStateFlow()

    private val _messages = MutableSharedFlow<Message>(extraBufferCapacity = 64)
    val messages: Flow<Message> = _messages.asSharedFlow()

    /**
     * Состав комнаты приходит сразу после Hello, а подписчик транспорта может
     * появиться позже (просадка планировщика). `messages` не имеет replay и
     * потерял бы этот кадр; тут храним последний состав отдельно для поздней подписки.
     * Протокол и кадры не меняются — это только локальная розетка.
     */
    private val _roster = MutableSharedFlow<RoomParticipants>(replay = 1)
    val roster: Flow<RoomParticipants> = _roster.asSharedFlow()

    private val handshake = CompletableDeferred<DeviceInfo>()
    private var job: Job? = null

    @Volatile
    private var failure: String? = null

    /** Last handshake/session failure reason, used to classify timeouts vs rejections. */
    val failureReason: String?
        get() = failure

    /** Ранний RoomParticipants до Welcome: не теряем, отдаём сразу после Welcome. */
    private var pendingRoster: RoomParticipants? = null

    /** Welcome, пришедший до публикации пира в run(): применяем при назначении _peer. */
    private var pendingWelcome: Welcome? = null

    fun start() {
        if (job != null) return
        job = scope.launch { run() }
    }

    suspend fun send(message: Message) {
        channel.send(MessageCodec.encode(message))
    }

    suspend fun close() {
        // Teardown must complete even when called from a cancelled peer job's
        // finally: otherwise cancelAndJoin throws and leaves the channel open.
        withContext(NonCancellable) {
            job?.cancelAndJoin()
            _state.value = MessageSessionState.Closed
        }
    }

    private suspend fun run() {
        _state.value = MessageSessionState.Handshaking

        // Hello подписывается ключом установки: authToken гостя привязан к
        // комнате, поэтому proof доказывает и владение ключом, и установку.
        val helloAuthToken = local.authToken
            .takeIf { local.role == Role.GUEST && it.isNotBlank() }
        val (helloSigningKey, helloKeyProof) = withContext(workDispatcher) {
            identity.publicKeyBase64() to identity.sign(
                MessageSigner.helloPayload(
                    roomId = roomId,
                    deviceId = local.id,
                    authToken = helloAuthToken.orEmpty(),
                    role = local.role.name,
                    channelBinding = channelBindingBase64,
                ),
            )
        }

        try {
            coroutineScope {
                val inbound = launch(workDispatcher) {
                    channel.incoming.collect { frame -> handleFrame(frame) }
                    if (!handshake.isCompleted) {
                        failure = "peer closed before Hello"
                        handshake.completeExceptionally(HandshakeException(failure!!))
                    }
                }

                bestEffort {
                    send(
                        Hello(
                            role = local.role,
                            deviceName = local.name.take(MAX_DEVICE_NAME_CHARS),
                            deviceId = local.id,
                            // Хост свой токен не шлёт вовсе: install-секрет хоста
                            // читал бы любой подключившийся до одобрения. Гостю токен
                            // хоста не нужен — approve/reconnect работают по токену гостя.
                            authToken = helloAuthToken,
                            media = local.media,
                            signingKey = helloSigningKey,
                            keyProof = helloKeyProof,
                        ),
                    )
                }

                val peer = try {
                    withTimeoutOrNull(handshakeTimeout) { handshake.await() }
                } catch (_: HandshakeException) {
                    null
                } catch (cancelled: CancellationException) {
                    throw cancelled
                }

                if (peer == null) {
                    failure = failure ?: "handshake timeout"
                    _state.value = MessageSessionState.Failed
                    inbound.cancel()
                    return@coroutineScope
                }

                _peer.value = peer
                pendingWelcome?.let {
                    pendingWelcome = null
                    applyWelcome(it)
                }
                _state.value = MessageSessionState.Ready

                inbound.join()
            }
        } finally {
            when {
                failure != null -> _state.value = MessageSessionState.Failed
                _state.value == MessageSessionState.Ready -> _state.value = MessageSessionState.Closed
            }
        }
    }

    private suspend fun handleFrame(frame: ByteArray) {
        val message = try {
            MessageCodec.decode(frame)
        } catch (_: SerializationException) {
            // Повреждённый кадр в уже открытой сессии можно пропустить.
            if (!handshake.isCompleted) {
                failure = "invalid message format"
                handshake.completeExceptionally(HandshakeException(failure!!))
            }
            return
        }

        when (message) {
            is Hello -> {
                // Replay Hello после завершения handshake отклоняем: смена
                // ключа/роли посреди сессии недопустима, а повтор из другого
                // соединения не пройдёт проверку channel binding.
                if (handshake.isCompleted) {
                    failure = "replayed hello"
                    bestEffort { send(ProtocolError(code = "replay", detail = failure)) }
                    _state.value = MessageSessionState.Failed
                    return
                }
                if (message.protocolVersion != protocolVersion) {
                    failure = "protocol ${message.protocolVersion} != $protocolVersion"
                    bestEffort {
                        send(ProtocolError(code = "version", detail = failure))
                    }
                    handshake.completeExceptionally(HandshakeException(failure!!))
                    return
                }
                if (message.role == local.role) {
                    failure = "role mismatch"
                    bestEffort { send(ProtocolError(code = "role", detail = failure)) }
                    handshake.completeExceptionally(HandshakeException(failure!!))
                    return
                }
                // v4 требует доказательства владения ключом: иначе авторство
                // снова доказывалось бы строкой id из сети.
                val peerKey = message.signingKey.orEmpty()
                val proof = message.keyProof.orEmpty()
                val identityValid = peerKey.isNotBlank() &&
                    MessageSigner.verify(
                        publicKeyBase64 = peerKey,
                        payload = MessageSigner.helloPayload(
                            roomId = roomId,
                            deviceId = message.deviceId.orEmpty(),
                            authToken = message.authToken.orEmpty(),
                            role = message.role.name,
                            channelBinding = channelBindingBase64,
                        ),
                        signatureBase64 = proof,
                    )
                val pinnedMismatch = pinnedPeerSigningKey != null &&
                    (peerKey != pinnedPeerSigningKey || peerKey.length > MAX_SIGNING_KEY_CHARS)
                if (!identityValid || pinnedMismatch) {
                    failure = if (pinnedMismatch) "host key mismatch" else "identity"
                    bestEffort {
                        send(
                            ProtocolError(
                                code = "identity",
                                detail = if (pinnedMismatch) "host key mismatch" else "bad key proof",
                            ),
                        )
                    }
                    handshake.completeExceptionally(HandshakeException(failure!!))
                    return
                }
                handshake.complete(
                    DeviceInfo(
                        role = message.role,
                        name = message.deviceName.take(MAX_DEVICE_NAME_CHARS),
                        media = message.media,
                        id = message.deviceId.orEmpty().take(MAX_DEVICE_ID_CHARS),
                        // Токен из Hello роли HOST не сохраняем: старые версии
                        // присылали install-секрет хоста, и гость не должен
                        // его запоминать — чужой секрет нам ни к чему.
                        authToken = if (message.role == Role.GUEST) {
                            message.authToken.orEmpty().take(MAX_AUTH_TOKEN_CHARS)
                        } else {
                            ""
                        },
                        signingKey = peerKey.take(MAX_SIGNING_KEY_CHARS),
                    ),
                )
            }

            is Ping -> {
                val receivedAt = clock()
                bestEffort {
                    send(
                        Pong(
                            nonce = message.nonce,
                            receivedAtNanos = receivedAt,
                            sentAtNanos = clock(),
                        ),
                    )
                }
            }

            is Welcome -> {
                if (_peer.value != null) applyWelcome(message) else pendingWelcome = message
            }

            is MediaUpdate -> {
                _peer.value = _peer.value?.copy(media = message.media)
                if (message.requestAnchor) _messages.emit(message)
            }

            is Bye -> {
                _peerClosed.value = message.reason ?: CloseReason.Closed
                _state.value = MessageSessionState.Closed
            }

            is ProtocolError -> {
                failure = "peer error: ${message.code}"
                handshake.completeExceptionally(HandshakeException(failure!!))
            }

            is RoomParticipants -> handleRoster(message)

            else -> _messages.emit(message)
        }
    }

    /**
     * Актуальное медиа хоста из Welcome применяем до публикации готовности:
     * Hello нёс снимок на момент подключения, за одобрение медиа могло смениться.
     * copy() сохраняет id/signingKey/authToken из Hello.
     */
    private suspend fun applyWelcome(message: Welcome) {
        _peer.value = _peer.value?.copy(
            name = message.deviceName.take(MAX_DEVICE_NAME_CHARS),
            media = message.media,
        )
        _welcomeReceived.value = true
        pendingRoster?.let {
            pendingRoster = null
            _roster.emit(it)
        }
    }

    private suspend fun handleRoster(message: RoomParticipants) {
        if (local.role != Role.GUEST) return
        if (_welcomeReceived.value) {
            _roster.emit(message)
        } else {
            // Хост мог отправить состав сразу после Welcome, и кадры пришли
            // в обратном порядке: буферизуем до Welcome.
            pendingRoster = message
        }
    }
}

/** Имя и id устройства приходят из сети: ограничиваем до показа в UI. */
internal const val MAX_DEVICE_NAME_CHARS = 32
internal const val MAX_DEVICE_ID_CHARS = 64
internal const val MAX_AUTH_TOKEN_CHARS = 64

/** X.509 DER P-256 ≈ 91 байт → base64 ≈ 124 символа; запас на будущее. */
internal const val MAX_SIGNING_KEY_CHARS = 512
