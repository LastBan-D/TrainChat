package dev.trainchat.net

import android.net.Network
import dev.trainchat.util.bestEffort
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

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
 * на запрос, ни подсунуть гостю чужой адрес. MAC покрывает и адрес, с
 * которого пришёл ответ: иначе записанный ответ можно было бы повторить
 * с другого адреса и увести гостя к себе. Неверный MAC или несовпадение
 * адреса — не терминальная ошибка: продолжаем слушать, пока не ответит
 * настоящий хост.
 */
object UdpDiscovery {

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
        bindAddress: String? = null,
    ) = withContext(Dispatchers.IO) {
        DatagramSocket(null).use { socket ->
            socket.reuseAddress = true
            socket.broadcast = true
            socket.soTimeout = 1_000
            val localBind = bindAddress?.let(InetAddress::getByName)
            // Limited broadcasts are delivered to wildcard listeners.
            socket.bind(InetSocketAddress(port))

            val buffer = ByteArray(MAX_PACKET)
            val safeName = hostName.replace('|', ' ').take(32)
            while (currentCoroutineContext().isActive) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: java.io.IOException) {
                    return@withContext
                }

                replyToQuery(socket, packet, psk, localBind, safeName)
            }
        }
    }

    private suspend fun replyToQuery(
        socket: DatagramSocket,
        packet: DatagramPacket,
        psk: ByteArray,
        localBind: InetAddress?,
        safeName: String,
    ) {
        val text = String(packet.data, 0, packet.length)
        val nonce = parseQuery(text, psk) ?: return
        // Адрес, который увидит гость, — это локальный адрес сокета
        // на маршруте до него. Пробуем подключённым пробным сокетом;
        // если не вышло — отвечаем без адреса (гость такой ответ
        // отклонит и повторит запрос), но никогда не подставляем
        // произвольный адрес.
        val localAddress = localAddressToward(packet.address) ?: return
        if (localBind != null && !localBind.isAnyLocalAddress && localAddress != localBind.hostAddress) return
        val reply = buildAnswer(psk, nonce, safeName, localAddress)

        val bytes = reply.toByteArray()
        bestEffort {
            socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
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
    ): DiscoveredHost? = withContext(Dispatchers.IO) {
        DatagramSocket().use { socket ->
            network?.bindSocket(socket)
            socket.broadcast = true
            socket.soTimeout = 1_000

            val broadcast = runCatching { InetAddress.getByName("255.255.255.255") }.getOrNull()
                ?: return@withContext null

            val startedAt = System.nanoTime()
            val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            var nonce: String? = null

            while (System.nanoTime() - startedAt < timeoutNanos) {
                currentCoroutineContext().ensureActive()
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
                packet.address?.hostAddress?.let { source ->
                    parseAnswer(psk, nonce, text, source)?.let { return@withContext it }
                }
            }
            null
        }
    }

    internal fun buildQuery(nonce: String, psk: ByteArray): String {
        val mac = hmac(psk, "$QUERY_PREFIX|$nonce")
        return "$QUERY_PREFIX|$nonce|$mac"
    }

    /** @return nonce, если MAC запроса верный. */
    internal fun parseQuery(text: String, psk: ByteArray): String? {
        val parts = text.split('|')
        if (parts.size != 3 || parts[0] != QUERY_PREFIX) return null
        val nonce = parts[1]
        val expected = hmac(psk, "$QUERY_PREFIX|$nonce")
        return nonce.takeIf { constantTimeEquals(expected, parts[2]) }
    }

    internal fun buildAnswer(
        psk: ByteArray,
        nonce: String,
        name: String,
        address: String,
    ): String {
        val mac = hmac(psk, "$ANSWER_PREFIX|$nonce|$name|$address")
        return "$ANSWER_PREFIX|$nonce|$name|$address|$mac"
    }

    /**
     * Проверяет ответ и привязку к адресу источника.
     * @param source адрес, с которого реально пришёл пакет.
     */
    internal fun parseAnswer(
        psk: ByteArray,
        expectedNonce: String?,
        text: String,
        source: String,
    ): DiscoveredHost? {
        if (expectedNonce == null) return null
        val parts = text.split('|')
        if (parts.size != 5 || parts[0] != ANSWER_PREFIX) return null
        val nonce = parts[1]
        if (nonce != expectedNonce) return null
        val name = parts[2].take(32)
        val address = parts[3]
        // Отвечать должен именно тот адрес, который хост назвал в MAC:
        // иначе записанный ответ можно повторить с чужого адреса.
        if (address != source) return null
        val expected = hmac(psk, "$ANSWER_PREFIX|$nonce|$name|$address")
        if (!constantTimeEquals(expected, parts[4])) return null
        return DiscoveredHost(address = address, name = name)
    }

    /** Локальный адрес, который увидит получатель [remote]. */
    private fun localAddressToward(remote: InetAddress): String? = runCatching {
        DatagramSocket().use { probe ->
            // connect() на UDP не шлёт пакетов, но выбирает маршрут и адрес.
            probe.connect(remote, 9)
            probe.localAddress?.hostAddress
        }
    }.getOrNull()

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
    private fun constantTimeEquals(
        a: String,
        b: String,
    ): Boolean = MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
