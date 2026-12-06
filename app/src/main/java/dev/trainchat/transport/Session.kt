package dev.trainchat.transport

import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import java.util.concurrent.atomic.AtomicBoolean

/** Как открыть канал: хост ждёт входящее, гость подключается по MAC. */
fun interface LinkConnector {
    suspend fun open(): Link
}

enum class SessionState {
    Idle,
    Connecting,
    Connected,
    Reconnecting,
    Closed,
}

/**
 * Живая сессия поверх [Link]: доставка кадров, heartbeat и автопереподключение.
 *
 * Состояния: Idle → Connecting → Connected → (Reconnecting → Connected)* → Closed.
 * При обрыве канал открывается заново, backoff не даёт крутить радио вхолостую.
 */
class Session(
    private val connector: LinkConnector,
    private val scope: CoroutineScope,
    private val config: SessionConfig = SessionConfig(),
) : FrameChannel {

    private val _state = MutableStateFlow(SessionState.Idle)
    val state: StateFlow<SessionState> = _state.asStateFlow()

    private val frames = Channel<ByteArray>(capacity = Channel.UNLIMITED)
    override val incoming: Flow<ByteArray> = frames.receiveAsFlow()

    private val activity = MutableStateFlow(Activity.Idle)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var link: Link? = null

    private var loop: Job? = null

    fun start() {
        if (loop != null) return
        loop = scope.launch { runLoop() }
    }

    /** Переключить профиль heartbeat: просмотр / чат / простой. */
    fun setActivity(value: Activity) {
        activity.value = value
    }

    override suspend fun send(payload: ByteArray) {
        val current = link ?: error("нет соединения")
        current.send(payload)
    }

    suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        loop?.cancelAndJoin()
        bestEffort { link?.close() }
        link = null
        frames.close()
        _state.value = SessionState.Closed
    }

    private suspend fun runLoop() {
        var attempt = 0

        while (!closed.get()) {
            _state.value = if (attempt == 0) SessionState.Connecting else SessionState.Reconnecting

            val opened = try {
                connector.open()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                attempt++
                delay(config.backoff.delayFor(attempt))
                continue
            }

            attempt = 0
            link = opened
            _state.value = SessionState.Connected

            try {
                supervisorScope {
                    val reader = launch {
                        opened.incoming.collect { frames.send(it) }
                    }
                    val heartbeat = launch { keepaliveLoop(opened) }

                    // Поток завершился — штатно или с ошибкой: связь больше не жива.
                    reader.join()
                    heartbeat.cancel()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // Считаем связь потерянной и уходим на переподключение.
            } finally {
                try {
                    opened.close()
                } catch (_: Exception) {
                    // канал уже мог закрыться сам
                }
                link = null
            }

            if (closed.get()) break

            _state.value = SessionState.Reconnecting
            attempt++
            delay(config.backoff.delayFor(attempt))
        }

        _state.value = SessionState.Closed
    }

    private suspend fun keepaliveLoop(link: Link) {
        while (true) {
            delay(config.keepalive.interval(activity.value))
            try {
                link.send(config.keepaliveFrame())
            } catch (error: CancellationException) {
                throw error
            } catch (_: Throwable) {
                // Отправка не прошла — закрываем канал, чтобы разбудить читателя.
                try {
                    link.close()
                } catch (_: Exception) {
                    // уже закрыт
                }
                return
            }
        }
    }
}

class SessionConfig(
    val keepalive: KeepalivePolicy = KeepalivePolicy(),
    val backoff: BackoffPolicy = BackoffPolicy(),
    /** Байты heartbeat-кадра; протокол подставит свой тип сообщения. */
    val keepaliveFrame: () -> ByteArray = { ByteArray(0) },
)
