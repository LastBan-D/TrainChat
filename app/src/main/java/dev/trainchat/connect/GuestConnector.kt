package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.BleUnavailable
import dev.trainchat.proto.CloseReason
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

internal class PeerClosedException(val reason: CloseReason) : Exception(reason.wireValue)

internal class GuestConnector(
    private val backoff: BackoffPolicy,
    private val openLink: suspend (PairingPayload) -> Link,
) {
    interface Lifecycle {
        fun isCurrent(): Boolean
        fun status(status: ConnectionStatus)
        fun onClosed(reason: CloseReason)
        fun closeChannel()
        fun fail(error: Throwable)

        /** Opens and runs the authenticated session; invokes [onEstablished] once the session is usable. */
        suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason?
    }

    // Цикл повторов сохраняет порядок работы с сетью и состояние попытки.
    @Suppress(
        "LongMethod",
        "TooGenericExceptionCaught",
        "CyclomaticComplexMethod",
        "NestedBlockDepth",
        "LoopWithTooManyJumpStatements",
        "ReturnCount",
    )
    suspend fun run(payload: PairingPayload, lifecycle: Lifecycle) {
        try {
            var failures = 0
            while (lifecycle.isCurrent()) {
                lifecycle.status(ConnectionStatus.Searching)
                try {
                    val link = openLink(payload)
                    val closeReason = lifecycle.onConnected(link) {
                        failures = 0
                    }
                    // Пока шёл handshake, пользователь мог закрыть комнату
                    // или начать новую: старая попытка не имеет права
                    // менять статус и запускать переподключение.
                    if (!lifecycle.isCurrent()) return
                    if (closeReason == CloseReason.ApprovalTimeout) {
                        failures++
                        DiagnosticsLog.add("гость: хост не подтвердил вовремя, повтор")
                        lifecycle.status(ConnectionStatus.Reconnecting)
                        delay(reconnectDelay(failures))
                        continue
                    }
                    if (closeReason != null) {
                        lifecycle.onClosed(closeReason)
                        return
                    }
                    lifecycle.status(ConnectionStatus.Reconnecting)
                    DiagnosticsLog.add("гость: связь потеряна, переподключаемся")
                    delay(300)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (closed: PeerClosedException) {
                    if (!lifecycle.isCurrent()) return
                    if (closed.reason == CloseReason.ApprovalTimeout) {
                        failures++
                        lifecycle.status(ConnectionStatus.Reconnecting)
                        delay(reconnectDelay(failures))
                        continue
                    }
                    lifecycle.onClosed(closed.reason)
                    return
                } catch (error: ConnectionRejectedException) {
                    // Неверный PSK/версия: повторять бессмысленно, показываем ошибку.
                    if (!lifecycle.isCurrent()) return
                    lifecycle.fail(error)
                    return
                } catch (error: Throwable) {
                    if (error is SecurityException || error is BleUnavailable) {
                        if (lifecycle.isCurrent()) lifecycle.fail(error)
                        return
                    }
                    failures++
                    DiagnosticsLog.addFailure("гость: попытка не удалась", error)
                    // Ошибка могла всплыть уже после нового join(): тогда
                    // закрывать общее состояние нельзя.
                    if (!lifecycle.isCurrent()) return
                    lifecycle.closeChannel()
                    lifecycle.status(ConnectionStatus.Reconnecting)
                    delay(reconnectDelay(failures))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (lifecycle.isCurrent()) lifecycle.fail(error)
        }
    }

    private fun reconnectDelay(failures: Int) = when {
        failures >= 20 -> maxOf(backoff.delayFor(failures), 30.seconds)
        failures >= 10 -> maxOf(backoff.delayFor(failures), 15.seconds)
        else -> backoff.delayFor(failures)
    }
}
