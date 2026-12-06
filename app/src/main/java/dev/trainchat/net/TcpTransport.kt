package dev.trainchat.net

import dev.trainchat.transport.Link
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket

/** TCP-сервер на хосте: принимает одного гостя. */
class TcpServer(private val port: Int) {

    suspend fun awaitClient(): Link = withContext(Dispatchers.IO) {
        ServerSocket(port).use { server ->
            val socket = server.accept()
            socket.tcpNoDelay = true
            TcpLink(socket)
        }
    }
}

/** TCP-клиент на госте: подключается к шлюзу точки доступа. */
object TcpClient {

    suspend fun connect(host: String, port: Int, timeoutMs: Int = 10_000): Link =
        withContext(Dispatchers.IO) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
            TcpLink(socket)
        }
}

/** Локальный IPv4-адрес — нужен для диагностики и ручного режима. */
object LocalAddresses {

    fun ipv4(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces()
            .toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { iface -> iface.inetAddresses.toList() }
            .filter { it is java.net.Inet4Address }
            .map { it.hostAddress ?: "" }
            .filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
}
