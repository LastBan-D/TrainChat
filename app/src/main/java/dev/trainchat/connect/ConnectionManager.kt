package dev.trainchat.connect

import android.content.Context
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpServer
import dev.trainchat.net.UdpDiscovery
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.transport.Link
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
 * Оба телефона должны быть в одной сети. Это может быть ручная точка доступа,
 * домашний роутер или Wi-Fi в поезде — приложению всё равно.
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

    val isHost: Boolean
        get() = roleOfSession == Role.HOST

    @Volatile
    private var roleOfSession: Role? = null

    fun startHosting() {
        reset()
        roleOfSession = Role.HOST
        job = scope.launch {
            _status.value = ConnectionStatus.Hosting
            try {
                val psk = ByteArray(32).also(secureRandom::nextBytes)
                val port = PairingPayload.DEFAULT_PORT

                _pairing.value = PairingPayload(
                    port = port,
                    pskBase64 = Base64.getEncoder().encodeToString(psk),
                    displayName = deviceName,
                )
                _localAddresses.value = LocalAddresses.ipv4()

                launch { UdpDiscovery.respond(port, deviceName) }

                val link = TcpServer(port).awaitClient()
                finishConnection(link, psk, Role.HOST)
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    fun join(payload: PairingPayload) {
        reset()
        roleOfSession = Role.GUEST
        job = scope.launch {
            _status.value = ConnectionStatus.Searching
            try {
                val host = UdpDiscovery.find(payload.port)
                _status.value = ConnectionStatus.Connecting
                val address = host?.address
                    ?: error("Телефон друга не найден в сети. Проверьте, что оба подключены к одной Wi-Fi сети.")

                val link = TcpClient.connect(address, payload.port)
                finishConnection(link, payload.psk(), Role.GUEST)
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    fun disconnect() {
        job?.cancel()
        job = null

        val currentMessages = messages
        val currentSecure = secure
        messages = null
        secure = null
        transport.detach()

        scope.launch {
            runCatching { currentMessages?.close() }
            runCatching { currentSecure?.close() }
        }

        _pairing.value = null
        _peer.value = null
        _localAddresses.value = emptyList()
        roleOfSession = null
        _status.value = ConnectionStatus.Idle
    }

    private suspend fun finishConnection(link: Link, psk: ByteArray, role: Role) {
        _status.value = ConnectionStatus.Handshaking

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
    }

    private fun reset() {
        disconnect()
        _error.value = null
    }

    private fun fail(error: Throwable) {
        if (error is CancellationException) throw error
        _error.value = friendlyError(error)
        _status.value = ConnectionStatus.Failed

        val currentMessages = messages
        val currentSecure = secure
        messages = null
        secure = null
        transport.detach()
        _pairing.value = null

        scope.launch {
            runCatching { currentMessages?.close() }
            runCatching { currentSecure?.close() }
        }
    }

    /** Технические ошибки превращаем в понятные подсказки. */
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
}
