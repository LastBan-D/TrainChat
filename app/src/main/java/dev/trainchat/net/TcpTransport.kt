package dev.trainchat.net

import android.net.Network
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.transport.Link
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** TCP-сервер на хосте: принимает гостей, в том числе несколько подряд. */
class TcpServer(
    private val port: Int,
    /**
     * Адрес интерфейса комнаты. null разрешён только тестами без сетевой
     * конфигурации; production caller обязан передать выбранный адрес.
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
    suspend fun start() {
        close()
        val server = withOwnedHandoff<ServerSocket, ServerSocket> { register ->
            withContext(Dispatchers.IO) {
                val bound = bind(bindAddress)
                register(bound)
                bound
            }
        }
        serverSocket = server
    }

    @Suppress("TooGenericExceptionCaught") // При любой ошибке bind сокет нужно закрыть и сохранить исходную причину.
    private fun bind(address: String?): ServerSocket {
        val server = ServerSocket()
        try {
            server.reuseAddress = true
            if (address.isNullOrBlank()) {
                server.bind(InetSocketAddress(port))
            } else {
                // Слушаем только адрес комнаты, а не 0.0.0.0.
                server.bind(InetSocketAddress(address, port))
                DiagnosticsLog.add("хост: TCP слушает интерфейс комнаты")
            }
            return server
        } catch (error: Throwable) {
            runCatching { server.close() }
            throw error
        }
    }

    /** Принять следующего гостя. Не закрывает слушающий сокет. */
    @Suppress("TooGenericExceptionCaught") // Любая ошибка создания Link должна закрыть сокет.
    suspend fun accept(): Link = withOwnedHandoff<Socket, Link> { register ->
        withContext(Dispatchers.IO) {
            val server = serverSocket ?: error("TCP-сервер не запущен")
            val socket = server.accept()
            // Владение фиксируется до первой операции, которая может
            // упасть: при отмене на выходе из withContext сокет закроет
            // withOwnedHandoff, а не потеряет его вместе с результатом.
            register(socket)
            try {
                socket.tcpNoDelay = true
                TcpLink(socket, firstFrameReadTimeoutMs, handshakeReadTimeoutMs)
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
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
    ): Link = connectWith(host, port, timeoutMs, network) { Socket() }

    /**
     * Шов для тестов владения сокетом. Если корутину отменят на выходе из
     * [withContext], результат блока не попадёт вызывающему коду, поэтому
     * зарегистрированный сокет обязан быть закрыт до потери владения.
     */
    internal suspend fun connectWith(
        host: String,
        port: Int,
        timeoutMs: Int = 10_000,
        network: Network? = null,
        socketFactory: () -> Socket,
    ): Link = withOwnedHandoff<Socket, Link> { register ->
        withContext(Dispatchers.IO) {
            val socket = socketFactory()
            register(socket)
            try {
                socket.tcpNoDelay = true
                // Для LocalOnlyHotspot трафик должен идти именно в эту сеть,
                // иначе Android может выбрать cellular/VPN.
                network?.bindSocket(socket)
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (error: Throwable) {
                runCatching { socket.close() }
                throw error
            }
            TcpLink(socket)
        }
    }
}

/**
 * Передаёт владение созданным ресурсом вызывающему коду ровно один раз.
 *
 * [block] регистрирует ресурс сразу после создания. Если блок завершится
 * ошибкой или корутину отменят при возврате значения с другого диспетчера,
 * зарегистрированный ресурс закрывается. После успешного возврата владение
 * переходит вызывающему, и повторное закрытие здесь не выполняется.
 */
internal suspend fun <R : AutoCloseable, T> withOwnedHandoff(
    block: suspend (register: (R) -> Unit) -> T,
): T {
    val owned = AtomicReference<R?>(null)
    var handedOff = false
    try {
        val value = block { resource -> owned.set(resource) }
        handedOff = true
        return value
    } finally {
        if (!handedOff) {
            owned.getAndSet(null)?.let { runCatching { it.close() } }
        }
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

    fun roomInterface(
        entries: List<LocalAddresses.Entry>,
        hotspot: Boolean,
        wifiInterfaceNames: Set<String> = emptySet(),
    ): LocalAddresses.Entry? {
        val supported = entries.filter { it.prefixLength in 1..32 }
        val accessPoint = supported.firstOrNull {
            it.iface.startsWith("ap") || it.iface.startsWith("swlan") || it.iface == "wlan1"
        }
        val systemWifi = supported.firstOrNull { it.iface in wifiInterfaceNames && it != accessPoint }
        val wifi = systemWifi ?: supported.firstOrNull { it.iface.startsWith("wlan") && it != accessPoint }
        val ethernet = supported.firstOrNull { it.iface.startsWith("eth") }
        return if (hotspot) accessPoint ?: systemWifi ?: wifi else systemWifi ?: wifi ?: ethernet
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
