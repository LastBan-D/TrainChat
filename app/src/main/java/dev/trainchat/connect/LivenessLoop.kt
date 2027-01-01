package dev.trainchat.connect

import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Ping
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Двусторонняя проверка живости канала. `MessageSession` автоматически
 * отвечает `Pong` на `Ping`, поэтому молчание дольше таймаута означает
 * потерю связи с устройством.
 */
internal suspend fun runLivenessLoop(
    link: Link,
    session: MessageSession,
    clockNanos: () -> Long = System::nanoTime,
) = coroutineScope {
    var nonce = Long.MIN_VALUE
    val lastTrafficAt = AtomicLong(clockNanos())

    val traffic = launch {
        session.messages.collect {
            lastTrafficAt.set(clockNanos())
        }
    }

    try {
        while (true) {
            delay(LIVENESS_INTERVAL_MS)
            if (clockNanos() - lastTrafficAt.get() > LIVENESS_TIMEOUT_NANOS) {
                DiagnosticsLog.add("связь: нет ответа дольше ${LIVENESS_TIMEOUT_MS} мс")
                bestEffort { link.close() }
                return@coroutineScope
            }

            val sentAt = clockNanos()
            if (sentAt - lastTrafficAt.get() < LIVENESS_INTERVAL_MS * 1_000_000L) continue
            nonce++
            try {
                session.send(Ping(nonce = nonce, sentAtNanos = sentAt))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                bestEffort { link.close() }
                return@coroutineScope
            }
        }
    } finally {
        traffic.cancel()
    }
}

private const val LIVENESS_INTERVAL_MS = 5_000L
private const val LIVENESS_TIMEOUT_MS = 18_000L
private const val LIVENESS_TIMEOUT_NANOS = LIVENESS_TIMEOUT_MS * 1_000_000L
