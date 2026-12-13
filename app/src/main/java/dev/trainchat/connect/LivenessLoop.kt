package dev.trainchat.connect

import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Ping
import dev.trainchat.proto.Pong
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Двусторонняя проверка живости канала. `MessageSession` автоматически
 * отвечает `Pong` на `Ping`, поэтому молчание дольше таймаута означает
 * half-open TCP, который иначе можно не заметить минутами.
 */
internal suspend fun runLivenessLoop(scope: CoroutineScope, link: Link, session: MessageSession) {
    var nonce = Long.MIN_VALUE
    var lastPongAt = System.nanoTime()

    val pongs = scope.launch {
        session.messages.collect { message ->
            if (message is Pong) {
                lastPongAt = System.nanoTime()
            }
        }
    }

    try {
        while (true) {
            delay(LIVENESS_INTERVAL_MS)
            if (System.nanoTime() - lastPongAt > LIVENESS_TIMEOUT_NANOS) {
                DiagnosticsLog.add("связь: нет ответа дольше ${LIVENESS_TIMEOUT_MS} мс")
                bestEffort { link.close() }
                return
            }

            val sentAt = System.nanoTime()
            nonce++
            try {
                session.send(Ping(nonce = nonce, sentAtNanos = sentAt))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                bestEffort { link.close() }
                return
            }
        }
    } finally {
        pongs.cancel()
    }
}

private const val LIVENESS_INTERVAL_MS = 3_000L
private const val LIVENESS_TIMEOUT_MS = 9_000L
private const val LIVENESS_TIMEOUT_NANOS = LIVENESS_TIMEOUT_MS * 1_000_000L
