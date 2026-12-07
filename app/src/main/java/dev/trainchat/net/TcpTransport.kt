package dev.trainchat.net

import android.net.Network
import dev.trainchat.transport.Link
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/** TCP-сервер на хосте: принимает гостей, в том числе несколько подряд. */
class TcpServer(private val port: Int) {

    @Volatile
    private var serverSocket: ServerSocket? = null

    /** Открыть слушающий сокет один раз; дальше вызывать [accept]. */
    suspend fun start() = withContext(Dispatchers.IO) {
        close()
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        serverSocket = server
    }

    /** Принять следующего гостя. Не закрывает слушающий сокет. */
    suspend fun accept(): Link = withContext(Dispatchers.IO) {
        val server = serverSocket ?: error("TCP-сервер не запущен")
        val socket = server.accept()
        socket.tcpNoDelay = true
        TcpLink(socket)
    }

    /** Совместимый одиночный режим для тестов и старых сценариев. */
    suspend fun awaitClient(): Link = withContext(Dispatchers.IO) {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(port))
        serverSocket = server
        try {
            val socket = server.accept()
            socket.tcpNoDelay = true
            TcpLink(socket)
        } finally {
            try {
                server.close()
            } catch (_: Exception) {
                // уже закрыт
            }
            serverSocket = null
        }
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

    fun ipv4(): List<String> = detailed().map { it.second }

    /** Пары «интерфейс → адрес», включая виртуальные: по ним видно, где мы в сети. */
    fun detailed(): List<Pair<String, String>> = runCatching {
        NetworkInterface.getNetworkInterfaces()
            .toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { iface ->
                iface.inetAddresses.toList()
                    .filterIsInstance<java.net.Inet4Address>()
                    .mapNotNull { address -> address.hostAddress?.let { iface.name to it } }
            }
    }.getOrDefault(emptyList())
}
