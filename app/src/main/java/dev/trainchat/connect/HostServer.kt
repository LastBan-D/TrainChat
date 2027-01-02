package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.RoomListener
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val HANDSHAKE_READ_TIMEOUT_MS = 10_000

@Suppress("LongParameterList")
internal class HostServer(
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val newListener: () -> RoomListener,
    private val peerJobs: MutableSet<Job>,
    private val preAuthLimiter: PreAuthLimiter,
    private val signingKey: () -> String,
) {
    private val secureRandom = SecureRandom()

    interface Lifecycle {
        fun isCurrent(): Boolean
        fun status(status: ConnectionStatus)
        fun server(server: RoomListener)
        fun room(payload: PairingPayload)
        fun fail(error: Throwable)
        suspend fun onPeer(link: Link, psk: ByteArray, onHandshakeFinished: () -> Unit)
    }

    @Suppress("LongMethod", "TooGenericExceptionCaught", "CyclomaticComplexMethod", "NestedBlockDepth", "LoopWithTooManyJumpStatements")
    suspend fun run(
        restore: PairingPayload?,
        lifecycle: Lifecycle,
    ) = coroutineScope {
        lifecycle.status(ConnectionStatus.StartingBle)
        var listener: RoomListener? = null
        try {
            val psk = restore?.psk() ?: ByteArray(32).also(secureRandom::nextBytes)
            val server = newListener()
            listener = server
            lifecycle.server(server)
            withContext(Dispatchers.IO) { server.start(RoomId.signingIdOfPsk(psk)) }
            // Первое обращение к Android Keystore может создать ключ (IPC).
            // hostServer.run стартует на Main, поэтому уводим его в IO.
            val hostSigningKey = withContext(Dispatchers.IO) {
                signingKey().takeIf { it.isNotBlank() }
            }

            if (!lifecycle.isCurrent()) return@coroutineScope
            lifecycle.room(
                PairingPayload(
                    port = server.port, // Reserved for history format compatibility.
                    pskBase64 = Base64.getEncoder().encodeToString(psk),
                    displayName = deviceName.take(32),
                    hostSigningKey = hostSigningKey,
                ),
            )
            lifecycle.status(ConnectionStatus.Hosting)
            while (lifecycle.isCurrent()) {
                val link = server.accept()

                val remote = server.address(link)
                val activeSessions = synchronized(peerJobs) { peerJobs.size }
                if (activeSessions >= MAX_CONCURRENT_SESSIONS) {
                    DiagnosticsLog.add(
                        "хост: отклонено лишнее подключение ($activeSessions/$MAX_CONCURRENT_SESSIONS)",
                    )
                    bestEffort { link.close() }
                    continue
                }
                // Лимит до аутентификации: слот занимается при приёме и
                // освобождается сразу после рукопожатия, а не по окончании
                // сессии. Иначе 8 молчащих клиентов закрыли бы комнату.
                val permit = preAuthLimiter.tryAcquire(remote)
                if (permit == null) {
                    DiagnosticsLog.add(
                        "хост: отклонено до аутентификации " +
                            "(${preAuthLimiter.activeCount()}/${PreAuthLimiter.MAX_TOTAL})",
                    )
                    bestEffort { link.close() }
                    continue
                }
                // Слот освобождается один раз — сразу после рукопожатия.
                val releaseSlot = { preAuthLimiter.release(permit) }
                val peerJob = scope.launch {
                    try {
                        lifecycle.onPeer(link, psk, releaseSlot)
                    } finally {
                        releaseSlot()
                    }
                }
                peerJobs.add(peerJob)
                // Слот освобождается и при отмене job до первой диспетчеризации:
                // finally/тело корутины в этом случае не выполняются.
                peerJob.invokeOnCompletion {
                    releaseSlot()
                    if (peerJob.isCancelled) scope.launch(NonCancellable + Dispatchers.IO) { bestEffort { link.close() } }
                    peerJobs.remove(peerJob)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (lifecycle.isCurrent()) lifecycle.fail(error)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { listener?.close() }
        }
    }

    private companion object {
        const val MAX_CONCURRENT_SESSIONS = 8
    }
}
