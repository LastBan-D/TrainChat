package dev.trainchat.net

import android.net.Network
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

data class DiscoveredHost(
    val address: String,
    val name: String,
)

/**
 * Автопоиск хоста в локальной сети по UDP.
 *
 * Работает с любой общей сетью: ручная точка доступа, роутер, Wi-Fi в поезде.
 * Гость широковещательно спрашивает «кто здесь хост?», хост отвечает своим
 * именем — дальше они соединяются по TCP.
 */
object UdpDiscovery {

    private const val QUERY = "TRAINCHAT_DISCOVER"
    private const val ANSWER = "TRAINCHAT_HERE"

    /** Хост: слушает запросы, пока корутину не отменят. */
    suspend fun respond(port: Int, hostName: String) = withContext(Dispatchers.IO) {
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.broadcast = true
            socket.soTimeout = 1_000
            socket.bind(InetSocketAddress(port))

            val buffer = ByteArray(256)
            while (currentCoroutineContext().isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Throwable) {
                    break
                }

                val text = String(packet.data, 0, packet.length)
                if (text != QUERY) continue

                val reply = "$ANSWER|$hostName".toByteArray()
                bestEffort {
                    socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                }
            }
        }
    }

    /**
     * Гость: ищем хост.
     * @return адрес и имя либо null, если за отведённое время никто не ответил.
     */
    suspend fun find(
        port: Int,
        timeoutMs: Long = 15_000,
        network: Network? = null,
    ): DiscoveredHost? =
        withContext(Dispatchers.IO) {
            DatagramSocket().use { socket ->
                network?.bindSocket(socket)
                socket.broadcast = true
                socket.soTimeout = 1_000

                val query = QUERY.toByteArray()
                val broadcast = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
                    ?: return@withContext null

                val deadline = System.currentTimeMillis() + timeoutMs

                while (System.currentTimeMillis() < deadline) {
                    bestEffort {
                        socket.send(DatagramPacket(query, query.size, broadcast, port))
                    }

                    val buffer = ByteArray(256)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }

                    val text = String(packet.data, 0, packet.length)
                    if (text.startsWith(ANSWER)) {
                        val name = text.substringAfter('|', "")
                        val address = packet.address?.hostAddress ?: continue
                        return@withContext DiscoveredHost(address = address, name = name)
                    }
                }
                null
            }
        }
}
