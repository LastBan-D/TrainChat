package dev.trainchat.net

import dev.trainchat.transport.FrameReader
import dev.trainchat.transport.FrameWriter
import dev.trainchat.transport.Link
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Канал поверх TCP-сокета.
 *
 * ВАЖНО: чтение ведёт ровно одна корутина на весь канал. Раньше `incoming`
 * был холодным flow — при повторной подписке (рукопожатие → расшифровка)
 * два читателя могли одновременно читать один сокет и «съедать» кадры.
 * Кадры складываются в очередь для одного активного потребителя.
 */
class TcpLink(
    private val socket: Socket,
    /**
     * Таймаут на первый кадр (фаза до аутентификации). Хосту нужен короткий
     * дедлайн: иначе «тихий» клиент держит слот сессии до основного таймаута.
     */
    private val firstFrameReadTimeoutMs: Int = 0,
    /** Таймаут остальных кадров рукопожатия после первого. */
    private val followUpReadTimeoutMs: Int = 0,
) : Link {

    /** Адрес подключившегося — для лимитов до аутентификации. */
    val remoteIp: String? = runCatching { socket.inetAddress?.hostAddress }.getOrNull()

    internal val localIp: String? = socket.localAddress?.hostAddress

    private val reader = FrameReader(socket.getInputStream())
    private val writer = FrameWriter(socket.getOutputStream())
    private val writeMutex = Mutex()

    // 2–4 кадра: медленный потребитель должен тормозить чтение сокета,
    // а не копить очередь (DoS буфером).
    private val frames = Channel<ByteArray>(capacity = 4)

    // Кадр — не больше 64 КиБ; 15 секунд хватает даже медленному Wi-Fi.
    private val writeTimeoutMs = 15_000L
    private val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val incoming: Flow<ByteArray> = frames.receiveAsFlow()

    init {
        if (firstFrameReadTimeoutMs > 0) {
            runCatching { socket.soTimeout = firstFrameReadTimeoutMs }
        }
        readerScope.launch {
            var firstFrame = firstFrameReadTimeoutMs > 0
            try {
                while (true) {
                    val frame = readFramePastDeadline() ?: break
                    if (firstFrame) {
                        // Первый кадр получен — переходим к обычному
                        // таймауту рукопожатия, дальше читаем без спешки.
                        firstFrame = false
                        if (followUpReadTimeoutMs > 0) {
                            runCatching { socket.soTimeout = followUpReadTimeoutMs }
                        }
                    }
                    frames.send(frame)
                }
            } catch (_: Throwable) {
                // сокет закрылся или пришёл мусор — поток завершаем
            } finally {
                frames.close()
            }
        }
    }

    /**
     * Reads the next frame. A read that began before the handshake deadline
     * was lifted keeps the old timeout; once the socket is unbounded again,
     * retry instead of dropping the link.
     */
    private fun readFramePastDeadline(): ByteArray? {
        while (true) {
            try {
                return reader.readFrame()
            } catch (timeout: SocketTimeoutException) {
                if (runCatching { socket.soTimeout }.getOrDefault(-1) != 0) throw timeout
            }
        }
    }

    override suspend fun send(payload: ByteArray) {
        // Сеть строго в IO: раньше запись шла с главного потока и падала
        // с NetworkOnMainThreadException на реальных устройствах.
        withContext(Dispatchers.IO) {
            writeMutex.withLock {
                // У сокета нет таймаута записи: если собеседник перестал
                // читать (нулевое окно), write() висит вечно и не реагирует
                // на отмену корутины. Закрываем сокет сторожевым таймером:
                // лучше разорвать зависшее соединение, чем занять поток и
                // слот сессии навсегда (DoS медленным читателем).
                val watchdog = readerScope.launch {
                    delay(writeTimeoutMs)
                    runCatching { socket.close() }
                }
                try {
                    writer.writeFrame(payload)
                } finally {
                    watchdog.cancel()
                }
            }
        }
    }

    /**
     * Таймаут чтения для фазы рукопожатия: «тихий» сокет не должен занимать
     * поток и слот бесконечно. 0 — без ограничения (обычная работа).
     */
    fun setReadTimeout(timeoutMs: Int) {
        runCatching { socket.soTimeout = timeoutMs }
    }

    override suspend fun close() {
        readerScope.cancel()
        frames.close()
        try {
            socket.close()
        } catch (_: Exception) {
            // уже закрыт
        }
    }
}
