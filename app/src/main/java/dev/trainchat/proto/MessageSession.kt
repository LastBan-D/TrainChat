package dev.trainchat.proto

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.MessageSigner
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.diag.TransferProbe
import dev.trainchat.transport.FrameChannel
import dev.trainchat.util.bestEffort
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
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
    /**
     * Legacy 32-bit signing domain (`RoomId.ofPsk`). Используется только в
     * compat-режиме с пирами 2.4.0/2.4.1, у которых нет 256-битного proof.
     * По умолчанию совпадает с [roomId] (так живут тесты и старые вызовы).
     */
    private val legacyRoomId: String = roomId,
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

    /** Latest stateful media frame survives the auth/pin window before transport attachment. */
    private val _mediaUpdates = MutableSharedFlow<MediaUpdate>(replay = 1, extraBufferCapacity = 16)
    val mediaUpdates: Flow<MediaUpdate> = _mediaUpdates.asSharedFlow()

    /**
     * Состав комнаты приходит сразу после Hello, а подписчик транспорта может
     * появиться позже (просадка планировщика). `messages` не имеет replay и
     * потерял бы этот кадр; тут храним последний состав отдельно для поздней подписки.
     * Протокол и кадры не меняются — это только локальная розетка.
     */
    private val _roster = MutableSharedFlow<RoomParticipants>(replay = 1)
    val roster: Flow<RoomParticipants> = _roster.asSharedFlow()

    private val handshake = CompletableDeferred<Unit>()
    private var job: Job? = null

    @Volatile
    private var failure: String? = null

    /** EOF/таймаут до Hello — временный сбой, а не отказ протокола. */
    @Volatile
    private var transientHandshakeFailure: Boolean = false

    /** Last handshake/session failure reason, used to classify timeouts vs rejections. */
    val failureReason: String?
        get() = failure

    /** True, если handshake прервался временно (обрыв/тишина до Hello). */
    val isTransientHandshakeFailure: Boolean
        get() = transientHandshakeFailure

    /**
     * Домен подписи, зафиксированный для этой сессии после проверки Hello:
     * 256-битный [roomId] для 2.4.2+ или legacy [legacySigningRoomId] для
     * совместимости с 2.4.0/2.4.1.
     */
    @Volatile
    var negotiatedSigningRoomId: String = roomId
        private set

    /** Legacy-домен этой комнаты (32 бита) для compat-проверок. */
    val legacySigningRoomId: String
        get() = legacyRoomId.ifBlank { roomId }

    /** True, когда собеседник доказал только legacy-домен (2.4.0/2.4.1). */
    @Volatile
    var peerUsesLegacySigningDomain: Boolean = false
        private set

    /**
     * Обновить медиа собеседника только после проверки подписи в транспорте.
     * Сетевые MediaUpdate/Welcome сами по себе `_peer.media` не меняют.
     */
    fun updatePeerMedia(media: MediaInfo?) {
        _peer.value = _peer.value?.copy(media = media?.boundedForWire())
    }

    /** Ранний RoomParticipants до Welcome: не теряем, отдаём сразу после Welcome. */
    private var pendingRoster: RoomParticipants? = null

    /** Welcome, пришедший до публикации пира в run(): применяем при назначении _peer. */
    private var pendingWelcome: Welcome? = null

    fun start() {
        if (job != null) return
        job = scope.launch { run() }
    }

    suspend fun send(message: Message) {
        withContext(workDispatcher) {
            val started = TransferProbe.begin()
            val payload = MessageCodec.encode(message)
            TransferProbe.end(TransferProbe.Phase.ENCODE, payload.size, started)
            channel.send(payload)
        }
    }

    internal class BulkReceipt(val nonce: Long) {
        val arrived = CompletableDeferred<Unit>()
    }

    private val nextBulkNonce = AtomicLong(-1)
    private val bulkReceipt = AtomicReference<BulkReceipt?>()

    /**
     * An authenticated Pong proves that the peer's ordered receiver has drained
     * the preceding chunk from the socket. It is not a durable chat receipt.
     * Reserve negative nonces independently from the sync clock's positive ones.
     */
    @Suppress("TooGenericExceptionCaught") // Release the receipt on every failed frame write.
    internal suspend fun sendBulkChunk(message: Message): BulkReceipt {
        val receipt = BulkReceipt(nextBulkNonce.getAndDecrement())
        check(bulkReceipt.compareAndSet(null, receipt))
        try {
            send(message)
            send(Ping(nonce = receipt.nonce, sentAtNanos = clock()))
            return receipt
        } catch (error: Exception) {
            bulkReceipt.compareAndSet(receipt, null)
            throw error
        }
    }

    internal suspend fun awaitBulkReceipt(receipt: BulkReceipt) {
        val started = TransferProbe.begin()
        try {
            val received = withTimeoutOrNull(15_000L) {
                receipt.arrived.await()
                true
            }
            if (received != true) {
                // A successfully returned socket write is not delivery. A
                // ready session that never drains the authenticated barrier
                // must enter the normal reconnect path, not remain Connected.
                _state.compareAndSet(MessageSessionState.Ready, MessageSessionState.Failed)
                throw IOException("Photo transport receipt timeout")
            }
            TransferProbe.end(TransferProbe.Phase.BULK_RECEIPT, 0, started)
        } finally {
            bulkReceipt.compareAndSet(receipt, null)
        }
    }

    private fun finishBulkReceipt() {
        bulkReceipt.getAndSet(null)?.arrived?.completeExceptionally(IOException("Session closed"))
    }

    suspend fun close() {
        // Teardown must complete even when called from a cancelled peer job's
        // finally: otherwise cancelAndJoin throws and leaves the channel open.
        withContext(NonCancellable) {
            job?.cancelAndJoin()
            finishBulkReceipt()
            _state.value = MessageSessionState.Closed
        }
    }

    private suspend fun run() {
        _state.value = MessageSessionState.Handshaking

        // Hello подписывается ключом установки: authToken гостя привязан к
        // комнате, поэтому proof доказывает и владение ключом, и установку.
        // keyProof остаётся в legacy-домене для пиров 2.4.0/2.4.1; keyProofV2
        // (256-битный домен) сигнализирует 2.4.2+ и проверяется приоритетно.
        val helloAuthToken = local.authToken
            .takeIf { local.role == Role.GUEST && it.isNotBlank() }
        val (helloSigningKey, helloKeyProof, helloKeyProofV2) = try {
            signHello(helloAuthToken)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure = "local identity unavailable"
            handshake.completeExceptionally(HandshakeException(failure!!))
            _state.value = MessageSessionState.Failed
            return
        }

        try {
            coroutineScope {
                val inbound = launch(workDispatcher) {
                    receiveFrames()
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
                            media = local.media?.boundedForWire(),
                            signingKey = helloSigningKey,
                            keyProof = helloKeyProof,
                            keyProofV2 = helloKeyProofV2,
                        ),
                    )
                }

                val peer = try {
                    withTimeoutOrNull(handshakeTimeout) { handshake.await() }
                } catch (_: HandshakeException) {
                    null
                }

                if (peer == null) {
                    if (failure == null) {
                        transientHandshakeFailure = true
                        failure = "handshake timeout"
                    }
                    _state.value = MessageSessionState.Failed
                    inbound.cancel()
                    return@coroutineScope
                }

                if (!_state.compareAndSet(MessageSessionState.Handshaking, MessageSessionState.Ready)) {
                    inbound.cancel()
                    return@coroutineScope
                }

                inbound.join()
            }
        } finally {
            finishBulkReceipt()
            when {
                failure != null -> _state.value = MessageSessionState.Failed
                _state.value == MessageSessionState.Ready -> _state.value = MessageSessionState.Closed
            }
        }
    }

    private suspend fun receiveFrames() {
        try {
            channel.incoming.catch { error ->
                if (error !is java.io.IOException) throw error
            }.collect { frame -> handleFrame(frame) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failure = "incoming message processing failed"
            handshake.completeExceptionally(HandshakeException(failure!!))
            _state.value = MessageSessionState.Failed
            return
        }
        if (!handshake.isCompleted) {
            transientHandshakeFailure = true
            failure = "peer closed before Hello"
            handshake.completeExceptionally(HandshakeException(failure!!))
        }
    }

    private suspend fun signHello(helloAuthToken: String?): Triple<String, String, String> {
        val legacyDomain = legacySigningRoomId
        return withContext(workDispatcher) {
            val legacyPayload = MessageSigner.helloPayload(
                roomId = legacyDomain,
                deviceId = local.id,
                authToken = helloAuthToken.orEmpty(),
                role = local.role.name,
                channelBinding = channelBindingBase64,
            )
            val legacyProof = identity.sign(legacyPayload)
            val boundedMedia = local.media?.boundedForWire()
            val v2Proof = identity.sign(
                MessageSigner.helloPayloadV2(
                    roomId = roomId,
                    deviceId = local.id,
                    authToken = helloAuthToken.orEmpty(),
                    role = local.role.name,
                    channelBinding = channelBindingBase64,
                    mediaName = boundedMedia?.name,
                    mediaSizeBytes = boundedMedia?.sizeBytes,
                    mediaDurationMs = boundedMedia?.durationMs,
                    mediaSha256 = boundedMedia?.sha256,
                ),
            )
            Triple(identity.publicKeyBase64(), legacyProof, v2Proof)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun handleFrame(frame: ByteArray) {
        val started = TransferProbe.begin()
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

        TransferProbe.end(TransferProbe.Phase.DECODE, frame.size, started)
        when (message) {
            is Hello -> {
                // Replay Hello после завершения handshake отклоняем: смена
                // ключа/роли посреди сессии недопустима, а повтор из другого
                // соединения не пройдёт проверку channel binding.
                if (handshake.isCompleted) {
                    failure = "replayed hello"
                    _state.value = MessageSessionState.Failed
                    withTimeoutOrNull(1.seconds) {
                        bestEffort { send(ProtocolError(code = "replay", detail = failure)) }
                    }
                    currentCoroutineContext().cancel()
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
                // снова доказывалось бы строкой id из сети. 2.4.2+ присылает
                // keyProofV2 (256-битный домен); старые 2.4.0/2.4.1 — только
                // keyProof в 32-битном legacy-домене. Если keyProofV2 есть,
                // он обязателен: невалидный v2-proof не откатывает к legacy.
                val peerKey = message.signingKey.orEmpty()
                val proof = message.keyProof.orEmpty()
                val proofV2 = message.keyProofV2.orEmpty()
                val legacyDomain = legacySigningRoomId
                val boundedHelloMedia = message.media?.boundedForWire()
                val identityValid = peerKey.isNotBlank() &&
                    if (proofV2.isNotBlank()) {
                        MessageSigner.verify(
                            publicKeyBase64 = peerKey,
                            payload = MessageSigner.helloPayloadV2(
                                roomId = roomId,
                                deviceId = message.deviceId.orEmpty(),
                                authToken = message.authToken.orEmpty(),
                                role = message.role.name,
                                channelBinding = channelBindingBase64,
                                mediaName = boundedHelloMedia?.name,
                                mediaSizeBytes = boundedHelloMedia?.sizeBytes,
                                mediaDurationMs = boundedHelloMedia?.durationMs,
                                mediaSha256 = boundedHelloMedia?.sha256,
                            ),
                            signatureBase64 = proofV2,
                        )
                    } else {
                        MessageSigner.verify(
                            publicKeyBase64 = peerKey,
                            payload = MessageSigner.helloPayload(
                                roomId = legacyDomain,
                                deviceId = message.deviceId.orEmpty(),
                                authToken = message.authToken.orEmpty(),
                                role = message.role.name,
                                channelBinding = channelBindingBase64,
                            ),
                            signatureBase64 = proof,
                        )
                    }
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
                peerUsesLegacySigningDomain = proofV2.isBlank()
                negotiatedSigningRoomId = if (proofV2.isNotBlank()) roomId else legacyDomain
                _peer.value = DeviceInfo(
                    role = message.role,
                    name = message.deviceName.take(MAX_DEVICE_NAME_CHARS),
                    // Медиа из legacy-Hello (2.4.0/2.4.1) не покрыто подписью:
                    // остаётся null до подписанного MediaUpdate/Welcome. В v2
                    // Hello медиа входит в helloPayloadV2 и аутентифицировано.
                    media = if (proofV2.isNotBlank()) boundedHelloMedia else null,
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
                )
                pendingWelcome?.let {
                    pendingWelcome = null
                    applyWelcome(it)
                }
                handshake.complete(Unit)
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

            is Pong -> {
                val receipt = bulkReceipt.get()
                if (receipt != null && message.nonce == receipt.nonce) {
                    receipt.arrived.complete(Unit)
                }
                // Liveness observes all traffic, including negative heartbeat
                // nonces and bulk receipts. Clock sync matches its own nonce.
                _messages.emit(message)
            }

            is Welcome -> {
                // Welcome — подтверждение хоста; гость не может перезаписать
                // имя/медиа хоста, прислав Welcome на хост.
                if (local.role != Role.GUEST) return
                if (_peer.value != null) applyWelcome(message) else pendingWelcome = message
            }

            is MediaUpdate -> {
                // Медиа меняет только подписанный MediaUpdate после проверки в
                // транспорте: здесь лишь эмитим кадр, включая requestAnchor=false.
                _mediaUpdates.emit(message)
                _messages.emit(message)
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
            media = message.media?.boundedForWire(),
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

/** Медиа-метаданные приходят из сети: не даём раздувать кадры/состояние. */
internal const val MAX_MEDIA_NAME_CHARS = 160
internal const val MAX_MEDIA_HASH_CHARS = 128

internal fun MediaInfo.boundedForWire(): MediaInfo = copy(
    name = name?.take(MAX_MEDIA_NAME_CHARS),
    sha256 = sha256?.take(MAX_MEDIA_HASH_CHARS),
)
