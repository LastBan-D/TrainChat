package dev.trainchat.net

import android.net.Network
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.transport.Link
import java.net.BindException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** TCP-сервер на хосте: принимает гостей, в том числе несколько подряд. */
class TcpServer(
    private val port: Int,
    /**
     * Адрес интерфейса комнаты. null — слушать все интерфейсы (совместимость
     * и тесты); в проде передаётся адрес Wi-Fi/точки доступа, чтобы сервер
     * не был доступен из cellular/VPN/Ethernet.
     */
    private val bindAddress: String? = null,
    /**
     * Короткий таймаут на первый кадр: хост не должен держать слот сессии
     * из-за молчащего подключения (см. pre-auth лимиты в ConnectionManager).
     */
    private val firstFrameReadTimeoutMs: Int = 0,
    private val handshakeReadTimeoutMs: Int = 0,
) {

    @Volatile
    private var serverSocket: ServerSocket? = null

    /**
     * Фактически занятый порт после [start]: при запрошенном порте 0 сюда
     * попадает назначенный ОС эфемерный. До [start] — запрошенный порт.
     */
    val localPort: Int
        get() = serverSocket?.localPort ?: port

    /** Открыть слушающий сокет один раз; дальше вызывать [accept]. */
    suspend fun start() = withContext(Dispatchers.IO) {
        close()
        val server = try {
            bind(bindAddress)
        } catch (error: BindException) {
            fallbackToWildcard(bindAddress, error)
        } catch (error: SocketException) {
            fallbackToWildcard(bindAddress, error)
        }
        serverSocket = server
    }

    private fun bind(address: String?): ServerSocket {
        val server = ServerSocket()
        server.reuseAddress = true
        if (address.isNullOrBlank()) {
            server.bind(InetSocketAddress(port))
        } else {
            // Слушаем только адрес комнаты, а не 0.0.0.0.
            server.bind(InetSocketAddress(address, port))
            DiagnosticsLog.add("хост: TCP слушает $address:$port")
        }
        return server
    }

    /**
     * Адрес комнаты мог исчезнуть (Wi-Fi переключился, AP ещё не поднялся):
     * лучше остаться доступным на всех интерфейсах, чем уронить комнату.
     */
    private fun fallbackToWildcard(address: String?, error: Exception): ServerSocket {
        DiagnosticsLog.add(
            "хост: не удалось слушать $address:$port " +
                "(${error.javaClass.simpleName}) — слушаем все интерфейсы",
        )
        return bind(null)
    }

    /** Принять следующего гостя. Не закрывает слушающий сокет. */
    suspend fun accept(): Link = withContext(Dispatchers.IO) {
        val server = serverSocket ?: error("TCP-сервер не запущен")
        val socket = server.accept()
        socket.tcpNoDelay = true
        TcpLink(socket, firstFrameReadTimeoutMs, handshakeReadTimeoutMs)
    }

    /** Прерывает ожидание подключения при закрытии комнаты. */
    fun close() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
            // уже закрыт
        }
        serverSocket = null
    }
}

/** TCP-клиент на госте: подключается к шлюзу точки доступа. */
object TcpClient {

    suspend fun connect(
        host: String,
        port: Int,
        timeoutMs: Int = 10_000,
        network: Network? = null,
    ): Link = withContext(Dispatchers.IO) {
        val socket = Socket()
        try {
            socket.tcpNoDelay = true
            // Для LocalOnlyHotspot трафик должен идти именно в эту сеть,
            // иначе Android может выбрать cellular/VPN.
            network?.bindSocket(socket)
            socket.connect(InetSocketAddress(host, port), timeoutMs)
        } catch (error: Throwable) {
            try {
                socket.close()
            } catch (_: Exception) {
                // уже закрыт
            }
            throw error
        }
        TcpLink(socket)
    }
}

/** Локальные IPv4-адреса — нужны для диагностики и ручного подключения. */
object LocalAddresses {

    /** Адрес интерфейса вместе с длиной префикса: по ней ограничиваем гостей. */
    data class Entry(
        val iface: String,
        val address: String,
        val prefixLength: Int,
    )

    /** Пары «интерфейс → адрес», включая виртуальные: по ним видно, где мы в сети. */
    fun detailed(): List<Pair<String, String>> = entries().map { entry -> entry.iface to entry.address }

    fun entries(): List<Entry> = runCatching {
        NetworkInterface.getNetworkInterfaces()
            .toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { iface ->
                iface.interfaceAddresses.mapNotNull { interfaceAddress ->
                    val address = interfaceAddress.address as? java.net.Inet4Address
                        ?: return@mapNotNull null
                    val host = address.hostAddress ?: return@mapNotNull null
                    Entry(
                        iface = iface.name,
                        address = host,
                        prefixLength = interfaceAddress.networkPrefixLength.toInt(),
                    )
                }
            }
    }.getOrDefault(emptyList())
}

/** Проверка, что удалённый адрес принадлежит подсети комнаты. */
object RoomSubnet {

    fun roomInterface(entries: List<LocalAddresses.Entry>, hotspot: Boolean): LocalAddresses.Entry? {
        val supported = entries.filter { it.prefixLength in 1..32 }
        val accessPoint = supported.firstOrNull {
            it.iface.startsWith("ap") || it.iface.startsWith("swlan") || it.iface == "wlan1"
        }
        val wifi = supported.firstOrNull { it.iface.startsWith("wlan") && it != accessPoint }
        val ethernet = supported.firstOrNull { it.iface.startsWith("eth") }
        return if (hotspot) accessPoint ?: wifi else wifi ?: ethernet
    }

    fun accepts(subnet: LocalAddresses.Entry?, localAddress: String?, remoteAddress: String): Boolean {
        if (subnet == null || subnet.address != localAddress) return false
        return matches(subnet.address, subnet.prefixLength, remoteAddress)
    }

    fun matches(roomAddress: String, prefixLength: Int, remoteAddress: String): Boolean = runCatching {
        if (prefixLength !in 1..32) return false
        val room = java.net.InetAddress.getByName(roomAddress) as java.net.Inet4Address
        val remote = java.net.InetAddress.getByName(remoteAddress) as java.net.Inet4Address
        val mask = if (prefixLength == 32) -1 else (-1 shl (32 - prefixLength))
        (room.toInt() and mask) == (remote.toInt() and mask)
    }.getOrDefault(false)

    private fun java.net.Inet4Address.toInt(): Int {
        val bytes = address
        return ((bytes[0].toInt() and 0xFF) shl 24) or
            ((bytes[1].toInt() and 0xFF) shl 16) or
            ((bytes[2].toInt() and 0xFF) shl 8) or
            (bytes[3].toInt() and 0xFF)
    }
}
