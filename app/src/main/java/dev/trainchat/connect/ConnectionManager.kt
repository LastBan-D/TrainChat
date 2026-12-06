package dev.trainchat.connect

import android.content.Context
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpServer
import dev.trainchat.net.UdpDiscovery
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Keepalive
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

enum class ConnectionStatus {
    Idle,
    Hosting,
    Searching,
    Connecting,
    Handshaking,
    Connected,
    Failed,
}

/**
 * Подключение по локальной сети:
 *
 * ```
 * хост: UDP-ответчик :8988 + TCP-сервер :8988
 * гость: UDP-поиск → TCP → шифрованный канал → рукопожатие
 * ```
 *
 * Оба телефона должны быть в одной сети. Если авто-поиск не сработал,
 * адрес хоста можно ввести вручную (он показан на экране хоста).
 */
class ConnectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val transport: SwitchableTransport,
) {

    private val appContext = context.applicationContext
    private val secureRandom = SecureRandom()

    private var job: Job? = null
    private var secure: SecureChannel? = null
    private var messages: MessageSession? = null
    private var tcpServer: TcpServer? = null

    private val _status = MutableStateFlow(ConnectionStatus.Idle)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _pairing = MutableStateFlow<PairingPayload?>(null)
    val pairing: StateFlow<PairingPayload?> = _pairing.asStateFlow()

    private val _peer = MutableStateFlow<DeviceInfo?>(null)
    val peer: StateFlow<DeviceInfo?> = _peer.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _localAddresses = MutableStateFlow<List<String>>(emptyList())
    val localAddresses: StateFlow<List<String>> = _localAddresses.asStateFlow()

    @Volatile
    private var roleOfSession: Role? = null

    /** Поколение попытки: ответы старых корутин не должны портить новое состояние. */
    private var generation = 0

    val isHost: Boolean
        get() = roleOfSession == Role.HOST

    fun startHosting() {
        reset()
        roleOfSession = Role.HOST
        val attemptGeneration = generation
        job = scope.launch {
            _status.value = ConnectionStatus.Hosting
            try {
                val psk = ByteArray(32).also(secureRandom::nextBytes)
                val port = PairingPayload.DEFAULT_PORT

                val addresses = LocalAddresses.detailed()
                    .sortedBy { (iface, _) ->
                        // Wi-Fi и точка доступа — первыми, мобильные сети — в конце.
                        if (iface.contains("wlan") || iface.startsWith("ap") || iface.contains("swlan")) 0 else 1
                    }
                _localAddresses.value = addresses.map { (iface, ip) -> "$iface: $ip" }
                DiagnosticsLog.add("хост: адреса ${_localAddresses.value.joinToString(", ")}")

                _pairing.value = PairingPayload(
                    port = port,
                    pskBase64 = Base64.getEncoder().encodeToString(psk),
                    displayName = deviceName,
                )
                DiagnosticsLog.add("хост: комната создана, порт $port")

                launch {
                    DiagnosticsLog.add("хост: UDP-ответчик запущен")
                    bestEffort { UdpDiscovery.respond(port, deviceName) }
                }

                var failures = 0
                val server = TcpServer(port)
                tcpServer = server

                while (failures < HOST_ACCEPT_ATTEMPTS) {
                    DiagnosticsLog.add("хост: ждём TCP-подключение")
                    val link = try {
                        server.awaitClient()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        failures++
                        DiagnosticsLog.add("хост: ожидание не удалось: ${error.message}")
                        if (failures >= HOST_ACCEPT_ATTEMPTS) throw error
                        delay(500)
                        continue
                    }

                    DiagnosticsLog.add("хост: клиент подключился")
                    try {
                        failures = 0
                        finishConnection(link, psk, Role.HOST)
                        _status.value = ConnectionStatus.Hosting
                        DiagnosticsLog.add("хост: связь потеряна, снова ждём")
                        delay(300)
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        failures++
                        DiagnosticsLog.add(
                            "хост: попытка $failures не удалась: ${error.message}",
                        )
                        bestEffort { link.close() }
                        closeChannel()
                        _status.value = ConnectionStatus.Hosting
                        delay(300)
                        if (failures >= HOST_ACCEPT_ATTEMPTS) throw error
                    }
                }
                error("не удалось принять подключение после $HOST_ACCEPT_ATTEMPTS попыток")
            } catch (error: Throwable) {
                if (attemptGeneration == generation) fail(error)
            }
        }
    }

    fun join(payload: PairingPayload) = connectAsGuest(payload, manualHost = null)

    /** Резервный путь: адрес хоста введён вручную. */
    fun joinAt(payload: PairingPayload, address: String) =
        connectAsGuest(payload, manualHost = address.trim())

    private fun connectAsGuest(payload: PairingPayload, manualHost: String?) {
        reset()
        roleOfSession = Role.GUEST
        val attemptGeneration = generation
        job = scope.launch {
            try {
                val address = manualHost?.takeIf { it.isNotBlank() } ?: run {
                    _status.value = ConnectionStatus.Searching
                    DiagnosticsLog.add("гость: ищем хост по UDP")
                    val found = UdpDiscovery.find(payload.port)
                    DiagnosticsLog.add("гость: поиск вернул ${found?.address ?: "ничего"}")
                    found?.address ?: error(
                        "Хост не найден в сети. Проверьте, что оба телефона в одной " +
                            "Wi-Fi-сети, или введите адрес хоста вручную.",
                    )
                }

                var failures = 0
                var lastError: Throwable? = null

                while (failures < CONNECT_ATTEMPTS) {
                    try {
                        _status.value = ConnectionStatus.Connecting
                        DiagnosticsLog.add(
                            "гость: подключение ${failures + 1} к $address:${payload.port}",
                        )
                        val link = TcpClient.connect(address, payload.port)
                        failures = 0
                        finishConnection(link, payload.psk(), Role.GUEST)
                        _status.value = ConnectionStatus.Connecting
                        DiagnosticsLog.add("гость: связь потеряна, переподключаемся")
                        delay(300)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        lastError = error
                        failures++
                        DiagnosticsLog.add(
                            "гость: попытка $failures не удалась: ${error.message}",
                        )
                        closeChannel()
                        if (failures < CONNECT_ATTEMPTS) delay(1_500)
                    }
                }
                throw lastError ?: IllegalStateException("Не удалось подключиться")
            } catch (error: Throwable) {
                if (attemptGeneration == generation) fail(error)
            }
        }
    }

    fun disconnect() {
        job?.cancel()
        job = null
        tcpServer?.close()
        tcpServer = null
        closeChannel()

        _pairing.value = null
        _peer.value = null
        _localAddresses.value = emptyList()
        roleOfSession = null
        _status.value = ConnectionStatus.Idle
    }

    private fun closeChannel() {
        val currentMessages = messages
        val currentSecure = secure
        messages = null
        secure = null
        transport.detach()
        if (currentMessages != null || currentSecure != null) {
            scope.launch {
                bestEffort { currentMessages?.close() }
                bestEffort { currentSecure?.close() }
            }
        }
    }

    private suspend fun finishConnection(link: Link, psk: ByteArray, role: Role) {
        _status.value = ConnectionStatus.Handshaking
        DiagnosticsLog.add("шифрование: начало (${role.name})")

        val channel = SecureChannel(
            raw = link,
            psk = psk,
            role = role,
            scope = scope,
        )
        secure = channel
        channel.handshake()
        check(channel.state.value == SecureChannelState.Ready) { "шифрованный канал не готов" }

        val session = MessageSession(
            channel = channel,
            local = DeviceInfo(role = role, name = deviceName),
            scope = scope,
        )
        messages = session
        session.start()

        val ready = withTimeout(10.seconds) {
            session.state.first {
                it == MessageSessionState.Ready || it == MessageSessionState.Failed
            }
        }
        check(ready == MessageSessionState.Ready) { "рукопожатие протокола не удалось" }

        _peer.value = session.peer.value
        _pairing.value = null
        transport.attach(session)
        _status.value = ConnectionStatus.Connected
        DiagnosticsLog.add("подключено: ${session.peer.value?.name ?: "собеседник"}")

        // Heartbeat: держит NAT-таблицу и вовремя замечает обрыв.
        val heartbeat = scope.launch {
            while (true) {
                delay(HEARTBEAT_MS)
                // Если трафик уже был, лишний heartbeat не нужен.
                if (channel.idleForNanos() >= HEARTBEAT_NANOS) {
                    bestEffort { session.send(Keepalive) }
                }
            }
        }

        try {
            // Ждём обрыва: когда канал закроется, внешний цикл переподключится.
            session.state.first {
                it == MessageSessionState.Closed || it == MessageSessionState.Failed
            }
        } finally {
            heartbeat.cancel()
        }

        DiagnosticsLog.add("соединение потеряно")
        closeChannel()
    }

    private fun reset() {
        generation++
        DiagnosticsLog.clear()
        disconnect()
        _error.value = null
    }

    private fun fail(error: Throwable) {
        if (error is CancellationException) throw error
        val message = friendlyError(error)
        _error.value = message
        _status.value = ConnectionStatus.Failed
        DiagnosticsLog.add("ошибка: $message")
        closeChannel()
        _pairing.value = null
    }

    private fun friendlyError(error: Throwable): String {
        val message = error.message.orEmpty()
        return when {
            message.contains("EACCES", ignoreCase = true) ->
                "Нет доступа к сети. Проверьте разрешения приложения."

            message.contains("ECONNREFUSED", ignoreCase = true) ->
                "Хост найден, но соединение отклонено. Возможно, комната уже закрыта."

            message.contains("timeout", ignoreCase = true) ||
                message.contains("timed out", ignoreCase = true) ->
                "Превышено время ожидания. Оба телефона должны быть в одной сети."

            message.contains("Network is unreachable", ignoreCase = true) ->
                "Нет сети. Подключите Wi-Fi."

            message.isBlank() -> error::class.simpleName ?: "Неизвестная ошибка"
            else -> message
        }
    }

    private companion object {
        const val HOST_ACCEPT_ATTEMPTS = 5
        const val CONNECT_ATTEMPTS = 3
        const val HEARTBEAT_MS = 60_000L
        val HEARTBEAT_NANOS = HEARTBEAT_MS * 1_000_000L
    }
}
