package dev.trainchat.net

import android.net.Network
import dev.trainchat.util.bestEffort
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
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
 *
 * Ответы аутентифицируются HMAC(PSK): без ключа комнаты нельзя ни ответить
 * на запрос, ни подсунуть гостю чужой адрес. Неверный MAC — не терминальная
 * ошибка: продолжаем слушать, пока не ответит настоящий хост.
 */
object UdpDiscovery {

    private const val LEGACY_QUERY = "TRAINCHAT_DISCOVER"
    private const val LEGACY_ANSWER = "TRAINCHAT_HERE"
    private const val QUERY_PREFIX = "TC2Q"
    private const val ANSWER_PREFIX = "TC2A"
    private const val MAC_ALGORITHM = "HmacSHA256"
    private const val NONCE_BYTES = 8
    private const val MAX_PACKET = 512

    private val random = SecureRandom()

    /** Хост: слушает запросы, пока корутину не отменят. */
    suspend fun respond(
        port: Int,
        hostName: String,
        psk: ByteArray,
    ) = withContext(Dispatchers.IO) {
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.broadcast = true
            socket.soTimeout = 1_000
            socket.bind(InetSocketAddress(port))

            val buffer = ByteArray(MAX_PACKET)
            val safeName = hostName.replace('|', ' ').take(32)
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
                val reply = when {
                    // Совместимость со старыми гостями 2.3.2.
                    text == LEGACY_QUERY -> "$LEGACY_ANSWER|$safeName"
                    else -> parseQuery(text, psk)?.let { nonce ->
                        val mac = hmac(psk, "$ANSWER_PREFIX|$nonce|$safeName")
                        "$ANSWER_PREFIX|$nonce|$safeName|$mac"
                    }
                } ?: continue

                val bytes = reply.toByteArray()
                bestEffort {
                    socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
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
        psk: ByteArray,
        timeoutMs: Long = 15_000,
        network: Network? = null,
    ): DiscoveredHost? =
        withContext(Dispatchers.IO) {
            DatagramSocket().use { socket ->
                network?.bindSocket(socket)
                socket.broadcast = true
                socket.soTimeout = 1_000

                val broadcast = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
                    ?: return@withContext null

                val deadline = System.currentTimeMillis() + timeoutMs
                var nonce: String? = null

                while (System.currentTimeMillis() < deadline) {
                    if (nonce == null) {
                        nonce = newNonce()
                        val query = buildQuery(nonce, psk).toByteArray()
                        bestEffort {
                            socket.send(DatagramPacket(query, query.size, broadcast, port))
                        }
                    }

                    val buffer = ByteArray(MAX_PACKET)
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        // Повторяем запрос с новым nonce: ответ на старый уже не ждём.
                        nonce = null
                        continue
                    }

                    val text = String(packet.data, 0, packet.length)
                    if (!text.startsWith(ANSWER_PREFIX)) continue
                    val parts = text.split('|')
                    if (parts.size != 4) continue
                    val answerNonce = parts[1]
                    val name = parts[2]
                    val mac = parts[3]
                    if (answerNonce != nonce) continue
                    val expected = hmac(psk, "$ANSWER_PREFIX|$answerNonce|$name")
                    if (!constantTimeEquals(expected, mac)) {
                        // Подделка/чужой ключ: не терминальная ошибка, ждём дальше.
                        continue
                    }
                    val address = packet.address?.hostAddress ?: continue
                    return@withContext DiscoveredHost(address = address, name = name)
                }
                null
            }
        }

    private fun buildQuery(nonce: String, psk: ByteArray): String {
        val mac = hmac(psk, "$QUERY_PREFIX|$nonce")
        return "$QUERY_PREFIX|$nonce|$mac"
    }

    /** @return nonce, если MAC запроса верный. Legacy-запрос не проходит. */
    private fun parseQuery(text: String, psk: ByteArray): String? {
        val parts = text.split('|')
        if (parts.size != 3 || parts[0] != QUERY_PREFIX) return null
        val nonce = parts[1]
        val expected = hmac(psk, "$QUERY_PREFIX|$nonce")
        return nonce.takeIf { constantTimeEquals(expected, parts[2]) }
    }

    private fun newNonce(): String {
        val bytes = ByteArray(NONCE_BYTES)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun hmac(psk: ByteArray, data: String): String {
        val mac = Mac.getInstance(MAC_ALGORITHM)
        mac.init(SecretKeySpec(psk, MAC_ALGORITHM))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Сравнение без раннего выхода по времени. */
    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
