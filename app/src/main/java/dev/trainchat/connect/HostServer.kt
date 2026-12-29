package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.HotspotCredentials
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.RoomSubnet
import dev.trainchat.net.TcpServer
import dev.trainchat.net.UdpDiscovery
import dev.trainchat.net.WifiHotspotController
import dev.trainchat.net.WifiSetupException
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal const val HANDSHAKE_READ_TIMEOUT_MS = 10_000

@Suppress("LongParameterList")
internal class HostServer(
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val hotspot: WifiHotspotController,
    private val localAddressEntries: () -> List<LocalAddresses.Entry>,
    private val backoff: BackoffPolicy,
    private val peerJobs: MutableSet<Job>,
    private val preAuthLimiter: PreAuthLimiter,
    private val signingKey: () -> String,
    private val wifiInterfaceNames: () -> Set<String>,
) {
    private val secureRandom = SecureRandom()

    interface Lifecycle {
        fun isCurrent(): Boolean
        fun status(status: ConnectionStatus)
        fun addresses(addresses: List<String>)
        fun server(server: TcpServer)
        fun room(payload: PairingPayload)
        fun fail(error: Throwable)
        fun hotspotLost(error: WifiSetupException) = fail(error)
        suspend fun onPeer(link: Link, psk: ByteArray, onHandshakeFinished: () -> Unit)
    }

    // Сохраняет порядок bind, публикации адреса и выдачи pre-auth слота.
    @Suppress("LongMethod", "TooGenericExceptionCaught", "CyclomaticComplexMethod", "NestedBlockDepth", "LoopWithTooManyJumpStatements")
    suspend fun run(
        createHotspot: Boolean,
        restore: PairingPayload?,
        port: Int?,
        bindHost: String?,
        lifecycle: Lifecycle,
    ) = coroutineScope {
        lifecycle.status(
            if (createHotspot) {
                ConnectionStatus.StartingHotspot
            } else {
                ConnectionStatus.Hosting
            },
        )
        try {
            val psk = restore?.psk() ?: ByteArray(32).also(secureRandom::nextBytes)
            // 0 разрешён только как тестовый шов: тогда ОС назначает
            // эфемерный порт, а в payload ниже уходит фактический.
            val requestedPort = port ?: restore?.port ?: PairingPayload.DEFAULT_PORT

            val hotspotCredentials: HotspotCredentials? = if (createHotspot) {
                try {
                    val credentials = withTimeoutOrNull(15.seconds) { hotspot.start(lifecycle::hotspotLost) }
                        ?: throw WifiSetupException("Таймаут создания точки доступа")
                    DiagnosticsLog.add("хост: точка доступа запущена")
                    credentials
                } catch (error: WifiSetupException) {
                    lifecycle.fail(error)
                    return@coroutineScope
                }
            } else {
                null
            }

            val addresses = withContext(Dispatchers.IO) { localAddressEntries() }
            val displayAddresses = addresses.map { "${it.iface}: ${it.address}" }
            if (!lifecycle.isCurrent()) return@coroutineScope
            lifecycle.addresses(displayAddresses)
            DiagnosticsLog.add("хост: найдено интерфейсов: ${displayAddresses.size}")
            val roomEntry = RoomSubnet.roomInterface(addresses, createHotspot, wifiInterfaceNames())
            if (bindHost == null && roomEntry == null) {
                throw WifiSetupException("Не найден интерфейс локальной сети для комнаты")
            }
            val hostAddress = if (hotspotCredentials == null) bindHost ?: roomEntry?.address else null

            // Сокет поднимаем ДО публикации payload: гости и UDP должны
            // видеть фактический порт (при 0 — назначенный ОС), а при
            // упавшем bind в память/сохранённую сессию не попадает
            // payload на мёртвый порт.
            var failures = 0
            val roomBindAddress = bindHost ?: roomEntry?.address
                ?: throw WifiSetupException("Не найден адрес интерфейса комнаты")
            val server = TcpServer(
                port = requestedPort,
                bindAddress = roomBindAddress,
                firstFrameReadTimeoutMs = PREAUTH_FIRST_FRAME_TIMEOUT_MS,
                handshakeReadTimeoutMs = HANDSHAKE_READ_TIMEOUT_MS,
            )
            lifecycle.server(server)
            server.start()
            val listenPort = server.localPort
            // Первое обращение к Android Keystore может создать ключ (IPC).
            // hostServer.run стартует на Main, поэтому уводим его в IO.
            val hostSigningKey = withContext(Dispatchers.IO) {
                signingKey().takeIf { it.isNotBlank() }
            }

            if (!lifecycle.isCurrent()) return@coroutineScope
            lifecycle.room(
                PairingPayload(
                    port = listenPort,
                    pskBase64 = Base64.getEncoder().encodeToString(psk),
                    displayName = deviceName.take(32),
                    wifiSsid = hotspotCredentials?.ssid,
                    wifiPassword = hotspotCredentials?.passphrase,
                    // Для LocalOnlyHotspot адрес шлюза надёжнее узнать у гостя
                    // из LinkProperties; список интерфейсов хоста может содержать
                    // Ethernet/VPN и ввести в заблуждение.
                    hostAddress = hostAddress,
                    hostSigningKey = hostSigningKey,
                ),
            )
            lifecycle.status(ConnectionStatus.Hosting)
            DiagnosticsLog.add("хост: комната создана, порт $listenPort")

            val responder = launch {
                DiagnosticsLog.add("хост: UDP-ответчик запущен")
                bestEffort { UdpDiscovery.respond(listenPort, deviceName, psk, roomBindAddress) }
            }

            // Хост принимает несколько гостей; каждая сессия живёт
            // независимо, а общий чат ретранслирует SwitchableTransport.
            while (true) {
                DiagnosticsLog.add("хост: ждём TCP-подключение")
                val link = try {
                    server.accept()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    // При закрытии комнаты accept() падает с "socket closed".
                    // Нельзя выставлять Reconnecting после disconnect(), иначе
                    // экран навсегда застревает в «Восстанавливаем связь».
                    if (!lifecycle.isCurrent()) {
                        responder.cancel()
                        return@coroutineScope
                    }
                    failures++
                    DiagnosticsLog.addFailure("хост: ожидание не удалось", error)
                    lifecycle.status(ConnectionStatus.Reconnecting)
                    delay(backoff.delayFor(failures))
                    continue
                }

                DiagnosticsLog.add("хост: клиент подключился")
                failures = 0
                val tcpLink = link as? dev.trainchat.net.TcpLink
                val remote = tcpLink?.remoteIp
                val subnet = try {
                    if (bindHost != null) {
                        LocalAddresses.Entry("", bindHost, 32)
                    } else {
                        withContext(Dispatchers.IO) {
                            RoomSubnet.roomInterface(localAddressEntries(), createHotspot, wifiInterfaceNames())
                        }
                    }
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { bestEffort { link.close() } }
                    throw cancelled
                }
                if (remote == null || !RoomSubnet.accepts(subnet, tcpLink.localIp, remote)) {
                    DiagnosticsLog.add("хост: подключение вне текущей подсети комнаты отклонено")
                    bestEffort { link.close() }
                    continue
                }
                // D: не даём одному сканеру занять все ресурсы комнаты.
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
                    peerJobs.remove(peerJob)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (lifecycle.isCurrent()) lifecycle.fail(error)
        }
    }

    private companion object {
        const val MAX_CONCURRENT_SESSIONS = 8
        const val PREAUTH_FIRST_FRAME_TIMEOUT_MS = 2_000
    }
}
