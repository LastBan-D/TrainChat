package dev.trainchat.connect

import android.content.Context
import android.net.Network
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.HotspotCredentials
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpServer
import dev.trainchat.net.UdpDiscovery
import dev.trainchat.net.WifiConnector
import dev.trainchat.net.WifiErrorKind
import dev.trainchat.net.WifiHotspotController
import dev.trainchat.net.WifiSetupException
import dev.trainchat.proto.Bye
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Participant
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Ping
import dev.trainchat.proto.Pong
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

enum class ConnectionStatus {
    Idle,
    StartingHotspot,
    Hosting,
    Searching,
    Connecting,
    Handshaking,
    Connected,
    WaitingApproval,
    Reconnecting,
    RoomClosed,
    Failed,
}

enum class ConnectionFailureKind {
    NONE,
    PERMISSION,
    LOCATION_OFF,
    WIFI_OFF,
    NETWORK_UNAVAILABLE,
    HOST_NOT_FOUND,
    HANDSHAKE,
    ROOM_CLOSED,
    JOIN_REJECTED,
    OTHER,
}

data class ConnectionFailure(
    val kind: ConnectionFailureKind,
    val message: String,
)

/** Гость, ожидающий подтверждения входа на хосте. */
data class JoinRequest(
    val peer: DeviceInfo,
)

/** Рукопожатие не удалось: неверный ключ, версия или отказ собеседника. */
class ConnectionRejectedException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Подключение по локальной сети с бесконечным переподключением.
 *
 * Хост слушает, гость ищет и подключается; при обрыве обе стороны уходят
 * в `Reconnecting` и повторяют с backoff 1/2/4/8 секунд, пока пользователь
 * не закроет комнату. Никаких «3 попытки и сдался».
 */
class ConnectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val transport: SwitchableTransport,
    private val localDeviceId: String = "",
    private val localMedia: () -> MediaInfo? = { null },
    private val requireApproval: Boolean = false,
) {

    private val appContext = context.applicationContext
    private val secureRandom = SecureRandom()
    private val backoff = BackoffPolicy()
    private val hotspot = WifiHotspotController(appContext)
    private val wifiConnector = WifiConnector(appContext)
    private val approvalMutex = Mutex()

    private var job: Job? = null
    private var secure: SecureChannel? = null
    private var messages: MessageSession? = null
    private var tcpServer: TcpServer? = null
    private var pendingApproval: CompletableDeferred<Boolean>? = null

    private val _status = MutableStateFlow(ConnectionStatus.Idle)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _pairing = MutableStateFlow<PairingPayload?>(null)
    val pairing: StateFlow<PairingPayload?> = _pairing.asStateFlow()

    /** Последний QR, с которым работали: нужен для истории комнат. */
    private val _lastPayload = MutableStateFlow<PairingPayload?>(null)
    val lastPayload: StateFlow<PairingPayload?> = _lastPayload.asStateFlow()

    private val _peer = MutableStateFlow<DeviceInfo?>(null)
    val peer: StateFlow<DeviceInfo?> = _peer.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _failure = MutableStateFlow<ConnectionFailure?>(null)
    val failure: StateFlow<ConnectionFailure?> = _failure.asStateFlow()

    private val _joinRequest = MutableStateFlow<JoinRequest?>(null)
    val joinRequest: StateFlow<JoinRequest?> = _joinRequest.asStateFlow()

    private val _localAddresses = MutableStateFlow<List<String>>(emptyList())
    val localAddresses: StateFlow<List<String>> = _localAddresses.asStateFlow()

    val participants: StateFlow<List<Participant>>
        get() = transport.participants

    @Volatile
    private var roleOfSession: Role? = null

    /** Поколение попытки: ответы старых корутин не портят новое состояние. */
    private var generation = 0

    val isHost: Boolean
        get() = roleOfSession == Role.HOST

    val localParticipantId: String
        get() = localDeviceId

    val localDisplayName: String
        get() = deviceName

    /**
     * @param createHotspot true — поднять LocalOnlyHotspot и положить SSID/пароль
     *        в QR; false — работать в уже существующей общей сети.
     */
    fun startHosting(createHotspot: Boolean = false, restore: PairingPayload? = null) {
        reset()
        roleOfSession = Role.HOST
        val attemptGeneration = generation
        job = scope.launch {
            _status.value = if (createHotspot) {
                ConnectionStatus.StartingHotspot
            } else {
                ConnectionStatus.Hosting
            }
            try {
                val psk = restore?.psk() ?: ByteArray(32).also(secureRandom::nextBytes)
                val port = restore?.port ?: PairingPayload.DEFAULT_PORT

                val hotspotCredentials: HotspotCredentials? = if (createHotspot) {
                    try {
                        val credentials = withTimeoutOrNull(15.seconds) { hotspot.start() }
                            ?: throw WifiSetupException("Таймаут создания точки доступа")
                        DiagnosticsLog.add("хост: точка доступа ${credentials.ssid} запущена")
                        credentials
                    } catch (error: WifiSetupException) {
                        fail(error)
                        return@launch
                    }
                } else {
                    null
                }

                val addresses = LocalAddresses.detailed()
                    .sortedBy { (iface, _) ->
                        if (iface.contains("wlan") || iface.startsWith("ap") || iface.contains("swlan")) 0 else 1
                    }
                _localAddresses.value = addresses.map { (iface, ip) -> "$iface: $ip" }
                DiagnosticsLog.add("хост: адреса ${_localAddresses.value.joinToString(", ")}")

                _pairing.value = PairingPayload(
                    port = port,
                    pskBase64 = Base64.getEncoder().encodeToString(psk),
                    displayName = deviceName.take(32),
                    wifiSsid = hotspotCredentials?.ssid,
                    wifiPassword = hotspotCredentials?.passphrase,
                    // Для LocalOnlyHotspot адрес шлюза надёжнее узнать у гостя
                    // из LinkProperties; список интерфейсов хоста может содержать
                    // Ethernet/VPN и ввести в заблуждение.
                    hostAddress = if (hotspotCredentials == null) {
                        addresses.firstOrNull { (iface, _) ->
                            iface.startsWith("tun").not() &&
                                iface.startsWith("ppp").not() &&
                                iface.startsWith("rmnet").not() &&
                                !iface.contains("happ")
                        }?.second
                    } else {
                        null
                    },
                )
                _lastPayload.value = _pairing.value
                saveSession(Role.HOST)
                _status.value = ConnectionStatus.Hosting
                DiagnosticsLog.add("хост: комната создана, порт $port")

                launch {
                    DiagnosticsLog.add("хост: UDP-ответчик запущен")
                    bestEffort { UdpDiscovery.respond(port, deviceName) }
                }

                var failures = 0
                val server = TcpServer(port)
                tcpServer = server
                server.start()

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
                        if (attemptGeneration != generation) return@launch
                        failures++
                        DiagnosticsLog.add("хост: ожидание не удалось: ${error.message}")
                        _status.value = ConnectionStatus.Reconnecting
                        delay(backoff.delayFor(failures))
                        continue
                    }

                    DiagnosticsLog.add("хост: клиент подключился")
                    failures = 0
                    scope.launch { handleHostPeer(link, psk, attemptGeneration) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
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
        _lastPayload.value = payload
        roleOfSession = Role.GUEST
        val attemptGeneration = generation
        job = scope.launch {
            try {
                var address: String? = manualHost?.takeIf { it.isNotBlank() }
                var network: Network? = null
                var failures = 0

                // Если в QR есть SSID/пароль — сначала подключаемся к точке
                // доступа хоста и привязываем сокеты именно к этой сети.
                if (manualHost == null && payload.hasWifi) {
                    _status.value = ConnectionStatus.Connecting
                    try {
                        network = wifiConnector.connect(payload.wifiSsid!!, payload.wifiPassword!!)
                        address = wifiConnector.gateway(network) ?: payload.hostAddress
                        DiagnosticsLog.add(
                            "гость: Wi-Fi ${payload.wifiSsid}, адрес ${address ?: "неизвестен"}",
                        )
                    } catch (error: WifiSetupException) {
                        if (!isTransientWifiError(error)) {
                            fail(error)
                            return@launch
                        }
                        // Wi-Fi выключили/сеть пропала на секунду — это не повод
                        // сдаваться: продолжаем цикл и пробуем снова.
                        failures++
                        DiagnosticsLog.add("гость: Wi-Fi временно недоступен: ${error.message}")
                        _status.value = ConnectionStatus.Reconnecting
                        delay(backoff.delayFor(failures))
                    }
                } else if (manualHost == null) {
                    address = payload.hostAddress
                }

                // Бесконечно: ищем, подключаемся, при потере — снова.
                while (true) {
                    if (manualHost == null && payload.hasWifi &&
                        (network == null || !wifiConnector.isAvailable(network))
                    ) {
                        _status.value = ConnectionStatus.Connecting
                        try {
                            network = wifiConnector.connect(payload.wifiSsid!!, payload.wifiPassword!!)
                            address = wifiConnector.gateway(network) ?: payload.hostAddress
                            DiagnosticsLog.add("гость: Wi-Fi переподключён")
                        } catch (error: WifiSetupException) {
                            if (!isTransientWifiError(error)) {
                                fail(error)
                                return@launch
                            }
                            failures++
                            DiagnosticsLog.add(
                                "гость: Wi-Fi временно недоступен: ${error.message}",
                            )
                            _status.value = ConnectionStatus.Reconnecting
                            delay(backoff.delayFor(failures))
                            continue
                        }
                    }

                    if (address == null) {
                        _status.value = ConnectionStatus.Searching
                        DiagnosticsLog.add("гость: ищем хост по UDP")
                        val found = UdpDiscovery.find(payload.port, network = network)
                        if (found == null) {
                            failures++
                            _status.value = ConnectionStatus.Reconnecting
                            DiagnosticsLog.add("гость: хост не найден, повтор")
                            delay(backoff.delayFor(failures))
                            continue
                        }
                        address = found.address
                        DiagnosticsLog.add("гость: найден ${found.address}")
                    }

                    val target = address
                    _status.value = ConnectionStatus.Connecting
                    DiagnosticsLog.add("гость: подключаемся к $target:${payload.port}")

                    try {
                        val link = TcpClient.connect(target, payload.port, network = network)
                        failures = 0
                        val closeReason = finishConnection(link, payload.psk(), Role.GUEST)
                        if (closeReason != null) {
                            handleGuestClose(closeReason)
                            return@launch
                        }
                        _status.value = ConnectionStatus.Reconnecting
                        DiagnosticsLog.add("гость: связь потеряна, переподключаемся")
                        delay(300)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (closed: PeerClosedException) {
                        handleGuestClose(closed.reason)
                        return@launch
                    } catch (error: ConnectionRejectedException) {
                        // Неверный PSK/версия: повторять бессмысленно, показываем ошибку.
                        fail(error)
                        return@launch
                    } catch (error: Throwable) {
                        failures++
                        DiagnosticsLog.add("гость: попытка не удалась: ${error.message}")
                        closeChannel()
                        _status.value = ConnectionStatus.Reconnecting
                        // Раз в несколько ошибок переискиваем хост: DHCP мог выдать другой адрес.
                        if (manualHost == null && failures % 3 == 0) {
                            address = null
                            if (payload.hasWifi) {
                                wifiConnector.release()
                                network = null
                            }
                        }
                        delay(backoff.delayFor(failures))
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (attemptGeneration == generation) fail(error)
            }
        }
    }

    fun setLocalReady(ready: Boolean) {
        transport.setLocalReady(ready)
    }

    /** Ответ хоста на запрос гостя. */
    fun approveJoin(accepted: Boolean) {
        pendingApproval?.complete(accepted)
        pendingApproval = null
    }

    /**
     * Пользовательское закрытие комнаты: сначала отправляем собеседнику `Bye`,
     * чтобы он не пытался переподключаться к уже закрытой комнате.
     */
    fun closeRoom() {
        generation++
        SettingsStore.clearSavedSession()
        roleOfSession?.let { role ->
            DiagnosticsLog.add("комната: закрытие (${role.name})")
        }
        scope.launch {
            bestEffort { transport.send(Bye(reason = "room_closed")) }
            delay(150)
            disconnect()
        }
    }

    /** Немедленное локальное отключение без сетевого уведомления. */
    fun disconnect() {
        job?.cancel()
        job = null
        tcpServer?.close()
        tcpServer = null
        hotspot.stop()
        wifiConnector.release()
        transport.closeAll()
        closeChannel()

        pendingApproval?.cancel()
        pendingApproval = null
        _joinRequest.value = null
        _pairing.value = null
        _peer.value = null
        _localAddresses.value = emptyList()
        roleOfSession = null
        clearFailure()
        _status.value = ConnectionStatus.Idle
    }

    private fun closeChannel() {
        val currentMessages = messages
        val currentSecure = secure
        messages = null
        secure = null
        _peer.value = null
        transport.detach()
        if (currentMessages != null || currentSecure != null) {
            scope.launch {
                bestEffort { currentMessages?.close() }
                bestEffort { currentSecure?.close() }
            }
        }
    }

    private data class Established(
        val session: MessageSession,
        val channel: SecureChannel,
    )

    private class PeerClosedException(val reason: String) : Exception(reason)

    private suspend fun handleHostPeer(link: Link, psk: ByteArray, attemptGeneration: Int) {
        var established: Established? = null
        var liveness: Job? = null
        try {
            established = establishConnection(link, psk, Role.HOST)
            if (attemptGeneration != generation || roleOfSession != Role.HOST) {
                return
            }
            val session = established.session
            transport.attachHostPeer(session)
            _peer.value = session.peer.value
            scope.launch {
                session.peer.collect { info ->
                    if (info != null && _status.value == ConnectionStatus.Connected) {
                        _peer.value = info
                    }
                }
            }
            _status.value = ConnectionStatus.Connected
            transport.broadcastSystem("join", session.peer.value?.name)
            DiagnosticsLog.add("хост: подключён ${session.peer.value?.name ?: "гость"}")

            liveness = scope.launch { livenessLoop(link, session) }
            session.state.first {
                it == MessageSessionState.Closed || it == MessageSessionState.Failed
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: ConnectionRejectedException) {
            DiagnosticsLog.add("хост: гость отклонён: ${rejected.message}")
        } catch (error: Throwable) {
            DiagnosticsLog.add("хост: ошибка сессии: ${error.message}")
        } finally {
            liveness?.cancel()
            established?.let { active ->
                transport.remove(active.session)
                transport.broadcastSystem("leave", active.session.peer.value?.name)
                bestEffort { active.session.close() }
                bestEffort { active.channel.close() }
            }
            bestEffort { link.close() }
            if (attemptGeneration == generation && roleOfSession == Role.HOST) {
                val remainingGuest = transport.participants.value.firstOrNull { !it.isHost }
                _peer.value = remainingGuest?.let {
                    DeviceInfo(role = Role.GUEST, name = it.name, id = it.id)
                }
                if (transport.participants.value.size <= 1) {
                    _status.value = ConnectionStatus.Hosting
                }
            }
        }
    }

    /**
     * @return причина штатного `Bye` либо null, если соединение оборвалось.
     */
    private suspend fun finishConnection(link: Link, psk: ByteArray, role: Role): String? {
        var established: Established? = null
        var liveness: Job? = null
        try {
            established = establishConnection(link, psk, role)
            val session = established.session
            secure = established.channel
            messages = session
            _peer.value = session.peer.value
            scope.launch {
                session.peer.collect { info ->
                    if (info != null && _status.value == ConnectionStatus.Connected) {
                        _peer.value = info
                    }
                }
            }
            _status.value = ConnectionStatus.Connected
            saveSession(role)
            DiagnosticsLog.add("подключено: ${session.peer.value?.name ?: "собеседник"}")

            liveness = scope.launch { livenessLoop(link, session) }
            session.state.first {
                it == MessageSessionState.Closed || it == MessageSessionState.Failed
            }
            return session.peerClosed.value
        } finally {
            liveness?.cancel()
            closeChannel()
            bestEffort { link.close() }
        }
    }

    private suspend fun establishConnection(link: Link, psk: ByteArray, role: Role): Established {
        if (role == Role.GUEST || transport.participants.value.size <= 1) {
            _status.value = ConnectionStatus.Handshaking
        }
        DiagnosticsLog.add("шифрование: начало (${role.name})")

        val channel = SecureChannel(
            raw = link,
            psk = psk,
            role = role,
            scope = scope,
        )
        try {
            try {
                channel.handshake()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                throw ConnectionRejectedException(
                    "Не удалось установить защищённое соединение. Проверьте QR-код.",
                    error,
                )
            }
            if (channel.state.value != SecureChannelState.Ready) {
                throw ConnectionRejectedException("Шифрованный канал не готов")
            }

            val session = MessageSession(
                channel = channel,
                local = DeviceInfo(
                    role = role,
                    name = deviceName,
                    media = localMedia(),
                    id = localDeviceId,
                ),
                scope = scope,
            )
            session.start()

            val ready = try {
                withTimeout(10.seconds) {
                    session.state.first {
                        it == MessageSessionState.Ready || it == MessageSessionState.Failed
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                throw ConnectionRejectedException("Истекло время рукопожатия протокола", timeout)
            }
            if (ready != MessageSessionState.Ready) {
                throw ConnectionRejectedException("Несовместимая версия протокола или отказ собеседника")
            }

            if (role == Role.HOST) {
                if (requireApproval) {
                    approvalMutex.withLock {
                        val decision = CompletableDeferred<Boolean>()
                        pendingApproval = decision
                        _joinRequest.value = JoinRequest(
                            peer = session.peer.value ?: DeviceInfo(role = Role.GUEST, name = "Гость"),
                        )
                        if (transport.participants.value.size <= 1) {
                            _status.value = ConnectionStatus.WaitingApproval
                        }
                        val approved = try {
                            withTimeoutOrNull(30.seconds) { decision.await() } ?: false
                        } finally {
                            pendingApproval = null
                            _joinRequest.value = null
                        }
                        if (!approved) {
                            bestEffort { session.send(Bye(reason = "join_rejected")) }
                            throw ConnectionRejectedException("Подключение гостя отклонено")
                        }
                    }
                }
                bestEffort {
                    session.send(
                        Welcome(
                            deviceName = deviceName.take(32),
                            media = localMedia(),
                        ),
                    )
                }
            } else {
                // Гость должен быть подписан на сообщения до Welcome:
                // хост сразу после Welcome присылает состав комнаты.
                transport.attach(session)
                val welcomed = withTimeoutOrNull(35.seconds) {
                    merge(
                        session.welcomeReceived.filter { it }.map { true },
                        session.state
                            .filter {
                                it == MessageSessionState.Closed ||
                                    it == MessageSessionState.Failed
                            }
                            .map { false },
                    ).first()
                } ?: false
                if (!welcomed) {
                    session.peerClosed.value?.let { reason ->
                        throw PeerClosedException(reason)
                    }
                    throw ConnectionRejectedException("Хост не подтвердил подключение")
                }
            }

            return Established(session = session, channel = channel)
        } catch (cancelled: CancellationException) {
            bestEffort { channel.close() }
            throw cancelled
        } catch (error: Throwable) {
            bestEffort { channel.close() }
            throw error
        }
    }

    /**
     * Двусторонняя проверка живости канала. `MessageSession` автоматически
     * отвечает `Pong` на `Ping`, поэтому молчание дольше таймаута означает
     * half-open TCP, который иначе можно не заметить минутами.
     */
    private suspend fun livenessLoop(link: Link, session: MessageSession) {
        var nonce = Long.MIN_VALUE
        var lastPongAt = System.nanoTime()

        val pongs = scope.launch {
            session.messages.collect { message ->
                if (message is Pong) {
                    lastPongAt = System.nanoTime()
                }
            }
        }

        try {
            while (true) {
                delay(LIVENESS_INTERVAL_MS)
                if (System.nanoTime() - lastPongAt > LIVENESS_TIMEOUT_NANOS) {
                    DiagnosticsLog.add("связь: нет ответа дольше ${LIVENESS_TIMEOUT_MS} мс")
                    bestEffort { link.close() }
                    return
                }

                val sentAt = System.nanoTime()
                nonce++
                try {
                    session.send(Ping(nonce = nonce, sentAtNanos = sentAt))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    bestEffort { link.close() }
                    return
                }
            }
        } finally {
            pongs.cancel()
        }
    }

    private fun reset() {
        generation++
        DiagnosticsLog.clear()
        disconnect()
        clearFailure()
    }

    private fun setFailure(kind: ConnectionFailureKind, message: String) {
        _error.value = message
        _failure.value = ConnectionFailure(kind = kind, message = message)
        _status.value = ConnectionStatus.Failed
        DiagnosticsLog.add("ошибка [$kind]: $message")
    }

    private fun clearFailure() {
        _error.value = null
        _failure.value = null
    }

    private fun saveSession(role: Role) {
        val payload = if (role == Role.HOST) _pairing.value else _lastPayload.value
        if (payload == null) return
        SettingsStore.savedSessionRole = role.name.lowercase()
        SettingsStore.savedSessionPayload = payload.encode()
        SettingsStore.savedSessionAt = System.currentTimeMillis()
    }

    private fun isTransientWifiError(error: WifiSetupException): Boolean = when (error.kind) {
        WifiErrorKind.WIFI_OFF,
        WifiErrorKind.LOCATION_OFF,
        WifiErrorKind.NETWORK_UNAVAILABLE,
        WifiErrorKind.OTHER,
        -> true

        WifiErrorKind.PERMISSION,
        WifiErrorKind.INVALID_CONFIG,
        -> false
    }

    private fun handleGuestClose(reason: String) {
        SettingsStore.clearSavedSession()
        if (reason == "join_rejected") {
            setFailure(ConnectionFailureKind.JOIN_REJECTED, "Ведущий отклонил подключение")
        } else {
            val message = "Ведущий закрыл комнату"
            _status.value = ConnectionStatus.RoomClosed
            _error.value = message
            _failure.value = ConnectionFailure(ConnectionFailureKind.ROOM_CLOSED, message)
            DiagnosticsLog.add("ошибка [ROOM_CLOSED]: $message")
        }
        wifiConnector.release()
        closeChannel()
    }

    private fun fail(error: Throwable) {
        if (error is CancellationException) throw error
        val kind = when (error) {
            is WifiSetupException -> when (error.kind) {
                WifiErrorKind.PERMISSION -> ConnectionFailureKind.PERMISSION
                WifiErrorKind.LOCATION_OFF -> ConnectionFailureKind.LOCATION_OFF
                WifiErrorKind.WIFI_OFF -> ConnectionFailureKind.WIFI_OFF
                WifiErrorKind.NETWORK_UNAVAILABLE -> ConnectionFailureKind.NETWORK_UNAVAILABLE
                else -> ConnectionFailureKind.OTHER
            }

            is ConnectionRejectedException -> ConnectionFailureKind.HANDSHAKE
            else -> ConnectionFailureKind.OTHER
        }
        setFailure(kind = kind, message = error.message ?: error::class.simpleName.orEmpty())
        hotspot.stop()
        wifiConnector.release()
        closeChannel()
    }

    private companion object {
        const val LIVENESS_INTERVAL_MS = 3_000L
        const val LIVENESS_TIMEOUT_MS = 9_000L
        const val LIVENESS_TIMEOUT_NANOS = LIVENESS_TIMEOUT_MS * 1_000_000L
    }
}
