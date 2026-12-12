package dev.trainchat.proto

import dev.trainchat.util.bestEffort
import dev.trainchat.transport.FrameChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
    private val handshakeTimeout: Duration = 5.seconds,
    private val protocolVersion: Int = PROTOCOL_VERSION,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {

    private val _state = MutableStateFlow(MessageSessionState.Idle)
    val state: StateFlow<MessageSessionState> = _state.asStateFlow()

    private val _peer = MutableStateFlow<DeviceInfo?>(null)
    val peer: StateFlow<DeviceInfo?> = _peer.asStateFlow()

    /** Причина штатного закрытия собеседником; null — обычный обрыв. */
    private val _peerClosed = MutableStateFlow<String?>(null)
    val peerClosed: StateFlow<String?> = _peerClosed.asStateFlow()

    private val _welcomeReceived = MutableStateFlow(false)
    val welcomeReceived: StateFlow<Boolean> = _welcomeReceived.asStateFlow()

    private val _messages = MutableSharedFlow<Message>(extraBufferCapacity = 64)
    val messages: Flow<Message> = _messages.asSharedFlow()

    private val handshake = CompletableDeferred<DeviceInfo>()
    private var job: Job? = null
    private var failure: String? = null

    fun start() {
        if (job != null) return
        job = scope.launch { run() }
    }

    suspend fun send(message: Message) {
        channel.send(MessageCodec.encode(message))
    }

    suspend fun close() {
        job?.cancelAndJoin()
        _state.value = MessageSessionState.Closed
    }

    private suspend fun run() {
        _state.value = MessageSessionState.Handshaking

        try {
            coroutineScope {
                val inbound = launch(workDispatcher) {
                    channel.incoming.collect { frame -> handleFrame(frame) }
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
                            authToken = local.authToken
                                .takeIf { local.role == Role.GUEST && it.isNotBlank() },
                            media = local.media,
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
        } catch (_: Exception) {
            // Любой мусор в канале не должен ронять сессию.
            return
        }

        when (message) {
            is Hello -> {
                if (message.protocolVersion != protocolVersion) {
                    failure = "protocol ${message.protocolVersion} != $protocolVersion"
                    bestEffort {
                        send(ProtocolError(code = "version", detail = failure))
                    }
                    handshake.completeExceptionally(HandshakeException(failure!!))
                    return
                }
                if (!handshake.isCompleted) {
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
                        ),
                    )
                }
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

            is Welcome -> _welcomeReceived.value = true

            is MediaUpdate -> {
                _peer.value = _peer.value?.copy(media = message.media)
            }

            is Bye -> {
                _peerClosed.value = message.reason ?: "closed"
                _state.value = MessageSessionState.Closed
            }

            is ProtocolError -> {
                failure = "peer error: ${message.code}"
                handshake.completeExceptionally(HandshakeException(failure!!))
            }

            else -> _messages.emit(message)
        }
    }
}

/** Имя и id устройства приходят из сети: ограничиваем до показа в UI. */
internal const val MAX_DEVICE_NAME_CHARS = 32
internal const val MAX_DEVICE_ID_CHARS = 64
internal const val MAX_AUTH_TOKEN_CHARS = 64
