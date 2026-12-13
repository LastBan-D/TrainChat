package dev.trainchat.connect

import android.content.Context
import android.net.Network
import androidx.annotation.VisibleForTesting
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.HotspotCredentials
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.RoomSubnet
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpServer
import dev.trainchat.net.UdpDiscovery
import dev.trainchat.net.WifiConnector
import dev.trainchat.net.WifiErrorKind
import dev.trainchat.net.WifiHotspotController
import dev.trainchat.net.WifiRetryPolicy
import dev.trainchat.net.WifiSetupException
import dev.trainchat.proto.Bye
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Participant
import dev.trainchat.proto.Ping
import dev.trainchat.proto.Pong
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import java.security.SecureRandom
import java.util.Base64
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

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
    private val localDeviceId: String = java.util.UUID.randomUUID().toString(),
    /** Ключ подписи установки: в проде — Android Keystore, в тестах — софт. */
    private val identity: DeviceIdentity = SoftwareDeviceIdentity,
    private val localMedia: () -> MediaInfo? = { null },
    private val requireApproval: Boolean = false,
    /**
     * Секрет установки для повторного входа без подтверждения. Пустой —
     * берётся из настроек и привязывается к комнате хоста (в тестах —
     * новый на каждый менеджер).
     */
    authToken: String = "",
    /**
     * Как гость открывает TCP-соединение. Шов для тестов: позволяет
     * задержать рукопожатие старой попытки, не меняя продовый путь.
     */
    private val openLink: suspend (host: String, port: Int, network: Network?) -> Link = { host, port, network ->
        TcpClient.connect(host, port, network = network)
    },
) {

    private val appContext = context.applicationContext
    private val secureRandom = SecureRandom()

    /** Явно переданный токен: используется как есть, без привязки к комнате. */
    private val explicitAuthToken: String? = authToken.takeIf { it.isNotBlank() }

    /** Секрет установки: из него выводится токен, который шлёт гость в Hello. */
    private val localAuthToken: String = explicitAuthToken ?: SettingsStore.installToken()
    private val backoff = BackoffPolicy()
    private val hotspot = WifiHotspotController(appContext)
    private val wifiConnector = WifiConnector(appContext)
    private val approvalMutex = Mutex()

    private var job: Job? = null
    private var closeJob: Job? = null
    private var secure: SecureChannel? = null
    private var messages: MessageSession? = null
    private var tcpServer: TcpServer? = null
    private var pendingApproval: CompletableDeferred<Boolean>? = null

    /** Сессии гостей на хосте: при закрытии комнаты их нужно отменить. */
    private val peerJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())

    /**
     * Лимит соединений до проверки PSK: без него клиент из локальной сети
     * занимал бы все слоты и комната была бы недоступна легальным гостям.
     */
    private val preAuthLimiter = PreAuthLimiter()

    /**
     * Секреты установки гостей, уже допущенных в эту комнату: после обрыва
     * связи их сессия создаётся заново, и повторное подтверждение мешает.
     *
     * Держим именно токен, а не id из Hello: id транслируется всем участникам,
     * поэтому по нему чужой гость мог бы пройти подтверждение, назвавшись
     * уже одобренным устройством. Гости 2.3.2 токена не присылают — им
     * подтверждение нужно каждый раз.
     *
     * Список живёт до reset()/disconnect(): при смене комнаты (новый
     * startHosting) одобрения сбрасываются, а токен гостя к тому же
     * пересчитывается от нового PSK — старый токен не действует.
     */
    private val approvedGuestTokens = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Привязка id к ключу подписи, выданная при допуске. Уже одобренная
     * установка не может молча представиться другим ключом — это была бы
     * попытка выдать себя за неё, в том числе пока она отключена.
     */
    private val approvedDeviceKeys = java.util.Collections.synchronizedMap(mutableMapOf<String, String>())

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

    /**
     * @param createHotspot true — поднять LocalOnlyHotspot и положить SSID/пароль
     *        в QR; false — работать в уже существующей общей сети.
     */
    /**
     * @param port конкретный порт вместо стандартного; 0 — эфемерный:
     *        ОС назначает порт при bind, в payload уходит фактический.
     * @param bindHost адрес комнаты для слушающего сокета; null — определить
     *        по интерфейсам (в тестах передаётся 127.0.0.1).
     */
    fun startHosting(
        createHotspot: Boolean = false,
        restore: PairingPayload? = null,
        port: Int? = null,
        bindHost: String? = null,
    ) {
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
                // 0 разрешён только как тестовый шов: тогда ОС назначает
                // эфемерный порт, а в payload ниже уходит фактический.
                val requestedPort = port ?: restore?.port ?: PairingPayload.DEFAULT_PORT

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

                val addresses = LocalAddresses.entries()
                    .sortedBy { entry ->
                        when {
                            entry.iface.startsWith("ap") || entry.iface.contains("swlan") -> 0
                            entry.iface.contains("wlan") -> 1
                            else -> 2
                        }
                    }
                _localAddresses.value = addresses.map { "${it.iface}: ${it.address}" }
                DiagnosticsLog.add("хост: адреса ${_localAddresses.value.joinToString(", ")}")

                // Адрес комнаты: Wi-Fi/AP-интерфейс, без VPN/cellular. Сокет
                // слушает wildcard и переживает смену IP; гостей с чужих
                // интерфейсов отсекаем по подсети комнаты на accept.
                val roomEntry = addresses.firstOrNull { entry ->
                    entry.iface.startsWith("tun").not() &&
                        entry.iface.startsWith("ppp").not() &&
                        entry.iface.startsWith("rmnet").not() &&
                        !entry.iface.contains("happ")
                }
                val roomAddress = roomEntry?.address
                val hostAddress = if (hotspotCredentials == null) roomAddress else null
                val filterAddress = bindHost ?: roomAddress
                val filterPrefix = if (bindHost != null) 32 else roomEntry?.prefixLength ?: 32
                // bindHost — только тестовый шов: в проде слушаем wildcard,
                // иначе смена Wi-Fi/DHCP оставит сокет на старом адресе.
                val listenAddress = bindHost

                // Сокет поднимаем ДО публикации payload: гости и UDP должны
                // видеть фактический порт (при 0 — назначенный ОС), а при
                // упавшем bind в память/сохранённую сессию не попадает
                // payload на мёртвый порт.
                var failures = 0
                val server = TcpServer(
                    port = requestedPort,
                    bindAddress = listenAddress,
                    firstFrameReadTimeoutMs = PREAUTH_FIRST_FRAME_TIMEOUT_MS,
                    handshakeReadTimeoutMs = HANDSHAKE_READ_TIMEOUT_MS,
                )
                tcpServer = server
                server.start()
                val listenPort = server.localPort

                _pairing.value = PairingPayload(
                    port = listenPort,
                    pskBase64 = Base64.getEncoder().encodeToString(psk),
                    displayName = deviceName.take(32),
                    wifiSsid = hotspotCredentials?.ssid,
                    wifiPassword = hotspotCredentials?.passphrase,
                    // Для LocalOnlyHotspot адрес шлюза надёжнее узнать у гостя
                    // из LinkProperties; список интерфейсов хоста может содержать
                    // Ethernet/VPN и ввести в заблуждение.
                    hostAddress = hostAddress,
                )
                _lastPayload.value = _pairing.value
                saveSession(Role.HOST)
                _status.value = ConnectionStatus.Hosting
                DiagnosticsLog.add("хост: комната создана, порт $listenPort")

                launch {
                    DiagnosticsLog.add("хост: UDP-ответчик запущен")
                    bestEffort { UdpDiscovery.respond(listenPort, deviceName, psk) }
                }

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
                    // Слушаем wildcard, но обслуживаем только сеть комнаты:
                    // гость с cellular/VPN/другого интерфейса не допускается.
                    val remote = (link as? dev.trainchat.net.TcpLink)?.remoteIp
                    if (filterAddress != null &&
                        remote != null &&
                        !RoomSubnet.matches(filterAddress, filterPrefix, remote)
                    ) {
                        DiagnosticsLog.add(
                            "хост: отказ $remote — вне подсети комнаты " +
                                "$filterAddress/$filterPrefix",
                        )
                        bestEffort { link.close() }
                        continue
                    }
                    // D: не даём одному сканеру занять все ресурсы комнаты.
                    val activeSessions = synchronized(peerJobs) { peerJobs.size }
                    if (activeSessions >= MAX_CONCURRENT_SESSIONS) {
                        DiagnosticsLog.add(
                            "хост: отклонено лишнее подключение ($activeSessions/$MAX_CONCURRENT_SESSIONS)",
                        )
                        bestEffort { link.close() }
                        continue
                    }
                    // Лимит до аутентификации: слот занимается при приёме и
                    // освобождается сразу после рукопожатия, а не по окончании
                    // сессии. Иначе 8 молчащих клиентов закрыли бы комнату.
                    val remoteIp = (link as? dev.trainchat.net.TcpLink)?.remoteIp
                    if (!preAuthLimiter.tryAcquire(remoteIp)) {
                        DiagnosticsLog.add(
                            "хост: отклонено до аутентификации " +
                                "(${preAuthLimiter.activeCount()}/${PreAuthLimiter.MAX_TOTAL}, $remoteIp)",
                        )
                        bestEffort { link.close() }
                        continue
                    }
                    // Слот освобождается один раз — сразу после рукопожатия.
                    val released = java.util.concurrent.atomic.AtomicBoolean(false)
                    val releaseSlot = {
                        if (released.compareAndSet(false, true)) {
                            preAuthLimiter.release(remoteIp)
                        }
                    }
                    val peerJob = scope.launch {
                        try {
                            handleHostPeer(link, psk, attemptGeneration, releaseSlot)
                        } finally {
                            releaseSlot()
                        }
                    }
                    peerJobs.add(peerJob)
                    peerJob.invokeOnCompletion { peerJobs.remove(peerJob) }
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
    fun joinAt(payload: PairingPayload, address: String) = connectAsGuest(payload, manualHost = address.trim())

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
                // Отдельный счётчик именно отказов Wi-Fi: сбрасывается при
                // успешном подключении к сети комнаты.
                var wifiFailures = 0

                // Если в QR есть SSID/пароль — сначала подключаемся к точке
                // доступа хоста и привязываем сокеты именно к этой сети.
                if (manualHost == null && payload.hasWifi) {
                    _status.value = ConnectionStatus.Connecting
                    try {
                        network = wifiConnector.connect(payload.wifiSsid!!, payload.wifiPassword!!)
                        wifiFailures = 0
                        address = wifiConnector.gateway(network) ?: payload.hostAddress
                        DiagnosticsLog.add(
                            "гость: Wi-Fi ${payload.wifiSsid}, адрес ${address ?: "неизвестен"}",
                        )
                    } catch (error: WifiSetupException) {
                        wifiFailures++
                        // «Сеть недоступна» — это и реальное отсутствие сети,
                        // и «Отмена» в системном окне. После нескольких таких
                        // отказов подряд прекращаем автоповтор, иначе диалог
                        // всплывает бесконечно и с экрана не уйти.
                        if (failWifiIfNeeded(error, wifiFailures)) return@launch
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
                    if (manualHost == null &&
                        payload.hasWifi &&
                        (network == null || !wifiConnector.isAvailable(network))
                    ) {
                        _status.value = ConnectionStatus.Connecting
                        try {
                            network = wifiConnector.connect(payload.wifiSsid!!, payload.wifiPassword!!)
                            wifiFailures = 0
                            address = wifiConnector.gateway(network) ?: payload.hostAddress
                            DiagnosticsLog.add("гость: Wi-Fi переподключён")
                        } catch (error: WifiSetupException) {
                            wifiFailures++
                            if (failWifiIfNeeded(error, wifiFailures)) return@launch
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
                        val found = UdpDiscovery.find(payload.port, payload.psk(), network = network)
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
                        val link = openLink(target, payload.port, network)
                        failures = 0
                        val closeReason = finishConnection(
                            link = link,
                            psk = payload.psk(),
                            role = Role.GUEST,
                            attemptGeneration = attemptGeneration,
                            isStillWanted = {
                                attemptGeneration == generation && roleOfSession == Role.GUEST
                            },
                        )
                        // Пока шёл handshake, пользователь мог закрыть комнату
                        // или начать новую: старая попытка не имеет права
                        // менять статус и запускать переподключение.
                        if (attemptGeneration != generation) return@launch
                        if (closeReason == "approval_timeout") {
                            failures++
                            DiagnosticsLog.add("гость: хост не подтвердил вовремя, повтор")
                            _status.value = ConnectionStatus.Reconnecting
                            delay(backoff.delayFor(failures))
                            continue
                        }
                        if (closeReason != null) {
                            handleGuestClose(closeReason, attemptGeneration)
                            return@launch
                        }
                        _status.value = ConnectionStatus.Reconnecting
                        DiagnosticsLog.add("гость: связь потеряна, переподключаемся")
                        delay(300)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (closed: PeerClosedException) {
                        if (attemptGeneration != generation) return@launch
                        handleGuestClose(closed.reason, attemptGeneration)
                        return@launch
                    } catch (error: ConnectionRejectedException) {
                        // Неверный PSK/версия: повторять бессмысленно, показываем ошибку.
                        if (attemptGeneration != generation) return@launch
                        fail(error)
                        return@launch
                    } catch (error: Throwable) {
                        failures++
                        DiagnosticsLog.add("гость: попытка не удалась: ${error.message}")
                        // Ошибка могла всплыть уже после нового join(): тогда
                        // закрывать общее состояние нельзя.
                        if (attemptGeneration != generation) return@launch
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
        val attemptGeneration = generation
        RoomHistoryRepository.clearLastSessionAsync()
        roleOfSession?.let { role ->
            DiagnosticsLog.add("комната: закрытие (${role.name})")
        }
        // Задача запоминается: если за отложенные 150 мс пользователь уже
        // создаст новую комнату, reset() её отменит, и `disconnect()` не
        // погасит только что открытую сессию.
        closeJob?.cancel()
        // `Bye` уходит сразу и не в отменяемой задаче: reset() отменяет
        // closeJob, но собеседник всё равно должен узнать о закрытии.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            bestEffort { transport.send(Bye(reason = "room_closed")) }
        }
        closeJob = scope.launch {
            delay(150)
            if (attemptGeneration == generation) disconnect()
        }
    }

    /**
     * Локальное завершение сессии по инициативе собеседника: увеличиваем
     * generation, чтобы цикл accept/join не принял закрытие сокета за обрыв
     * и не ушёл в Reconnecting, затем гасим всё и возвращаемся в Idle.
     */
    private fun endSessionLocally() {
        generation++
        RoomHistoryRepository.clearLastSessionAsync()
        disconnect()
    }

    /** Немедленное локальное отключение без сетевого уведомления. */
    fun disconnect() {
        job?.cancel()
        job = null
        // Гостевые сессии живут в общем scope и сами не завершатся: без отмены
        // рукопожатие могло доехать до Welcome уже после закрытия комнаты.
        val peersToCancel = synchronized(peerJobs) { peerJobs.toList() }
        peersToCancel.forEach { it.cancel() }
        peerJobs.clear()
        approvedGuestTokens.clear()
        approvedDeviceKeys.clear()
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

    /** Принудительно закрыть всё, что установлено (disconnect/fail). */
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

    /**
     * Закрыть ресурсы одной попытки. Общие поля и транспорт трогаем только
     * если они всё ещё принадлежат этой попытке: поздний `finally` старого
     * `finishConnection` не должен сносить уже установленную новую сессию.
     */
    @VisibleForTesting
    internal fun closeEstablished(established: Established?) {
        if (established == null) return
        val ownsMessages = messages === established.session
        val ownsSecure = secure === established.channel
        if (ownsMessages) messages = null
        if (ownsSecure) secure = null
        if (ownsMessages || ownsSecure) {
            _peer.value = null
            transport.detach(established.session)
        }
        scope.launch {
            bestEffort { established.session.close() }
            bestEffort { established.channel.close() }
        }
    }

    @VisibleForTesting
    internal data class Established(
        val session: MessageSession,
        val channel: SecureChannel,
    )

    private class PeerClosedException(val reason: String) : Exception(reason)

    private suspend fun handleHostPeer(
        link: Link,
        psk: ByteArray,
        attemptGeneration: Int,
        onHandshakeFinished: () -> Unit = {},
    ) {
        var established: Established? = null
        var liveness: Job? = null
        var peerWatch: Job? = null
        try {
            established = try {
                establishConnection(link, psk, Role.HOST) {
                    attemptGeneration == generation && roleOfSession == Role.HOST
                }
            } finally {
                // Рукопожатие завершено (успехом или отказом): pre-auth слот
                // больше не нужен, его нельзя держать до конца сессии.
                onHandshakeFinished()
            }
            if (attemptGeneration != generation || roleOfSession != Role.HOST) {
                return
            }
            val session = established.session
            if (!transport.attachHostPeer(session)) {
                // id уже занят другой установкой: подпись не должна
                // расходиться с выданным id, поэтому не пускаем.
                bestEffort { session.send(Bye(reason = "identity_conflict")) }
                throw ConnectionRejectedException("Устройство с таким id уже подключено")
            }
            _peer.value = session.peer.value
            peerWatch = scope.launch {
                session.peer.collect { info ->
                    if (info != null &&
                        attemptGeneration == generation &&
                        _status.value == ConnectionStatus.Connected
                    ) {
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
            // Коллектор `session.peer` живёт в общем scope приложения;
            // без отмены при каждом реконнекте оставался бы мёртвый
            // collector и сама сессия до конца жизни процесса.
            peerWatch?.cancel()
            val closeReason = established?.session?.peerClosed?.value
            established?.let { active ->
                transport.remove(active.session)
                // Поздний finally старой хост-попытки не должен рассылать
                // «гость вышел» участникам уже новой комнаты.
                if (attemptGeneration == generation) {
                    transport.broadcastSystem("leave", active.session.peer.value?.name)
                }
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
                    val noOtherPeerJobs = synchronized(peerJobs) { peerJobs.size <= 1 }
                    if (closeReason == "room_closed" && noOtherPeerJobs) {
                        // Гость нажал «Отключиться»: в сценарии двух телефонов
                        // комната закрывается у обоих, а не остаётся висеть
                        // у ведущего в режиме ожидания. Если параллельно ещё
                        // идёт handshake другого гостя, не обрываем его.
                        DiagnosticsLog.add("хост: гость закрыл комнату, завершаем сессию")
                        endSessionLocally()
                    } else {
                        _status.value = ConnectionStatus.Hosting
                    }
                }
            }
        }
    }

    /**
     * @return причина штатного `Bye` либо null, если соединение оборвалось.
     */
    private suspend fun finishConnection(
        link: Link,
        psk: ByteArray,
        role: Role,
        attemptGeneration: Int,
        isStillWanted: () -> Boolean = { true },
    ): String? {
        var established: Established? = null
        var liveness: Job? = null
        var peerWatch: Job? = null
        try {
            established = establishConnection(link, psk, role, isStillWanted)
            // Пока шло рукопожатие, комнату закрыли или начали новое
            // подключение: не публикуем устаревшее состояние.
            if (!isStillWanted()) return null
            val session = established.session
            secure = established.channel
            messages = session
            _peer.value = session.peer.value
            peerWatch = scope.launch {
                session.peer.collect { info ->
                    if (info != null &&
                        attemptGeneration == generation &&
                        _status.value == ConnectionStatus.Connected
                    ) {
                        _peer.value = info
                    }
                }
            }
            _status.value = ConnectionStatus.Connected
            if (isStillWanted()) saveSession(role)
            DiagnosticsLog.add("подключено: ${session.peer.value?.name ?: "собеседник"}")

            liveness = scope.launch { livenessLoop(link, session) }
            session.state.first {
                it == MessageSessionState.Closed || it == MessageSessionState.Failed
            }
            return session.peerClosed.value
        } finally {
            liveness?.cancel()
            peerWatch?.cancel()
            closeEstablished(established)
            bestEffort { link.close() }
        }
    }

    /**
     * Что кладём в `Hello.authToken`.
     *
     * Хост не отправляет свой install-секрет вообще: до одобрения его
     * прочитал бы любой подключившийся, а хосту для approve/reconnect
     * нужен токен ГОСТЯ — он и так приходит в Hello. Гость шлёт токен,
     * привязанный к конкретной комнате (PSK из QR): утечка такой
     * производной действует только на эту комнату и умирает вместе с
     * PSK при смене комнаты. Явный токен из конструктора не привязываем —
     * на нём проверяются границы длины 31/32 символа в тестах протокола.
     */
    private fun authTokenForHello(role: Role, psk: ByteArray): String {
        if (role == Role.HOST) return ""
        explicitAuthToken?.let { return it }
        val roomKey = Base64.getEncoder().encodeToString(psk)
        return SettingsStore.hostScopedToken(localAuthToken, roomKey)
    }

    private suspend fun establishConnection(
        link: Link,
        psk: ByteArray,
        role: Role,
        isStillWanted: () -> Boolean = { true },
    ): Established {
        if (role == Role.GUEST || transport.participants.value.size <= 1) {
            _status.value = ConnectionStatus.Handshaking
        }
        DiagnosticsLog.add("шифрование: начало (${role.name})")
        // D: гость, который подключился и молчит, не держит слот вечно.
        // Хост уже получил короткий таймаут на первый кадр из TcpServer;
        // перетирать его основным нельзя — иначе лимит не сработает.
        if (role == Role.GUEST) {
            (link as? dev.trainchat.net.TcpLink)?.setReadTimeout(HANDSHAKE_READ_TIMEOUT_MS)
        }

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
                // Таймаут/обрыв — временная проблема, повторяем. А вот
                // несовпадение PSK или версии повторять бессмысленно.
                if (isTransientHandshakeError(error)) throw error
                throw ConnectionRejectedException(
                    "Не удалось установить защищённое соединение. Проверьте QR-код.",
                    error,
                )
            }
            if (channel.state.value != SecureChannelState.Ready) {
                throw ConnectionRejectedException("Шифрованный канал не готов")
            }
            // Дальше работает liveness/пинги, а не таймаут сокета.
            (link as? dev.trainchat.net.TcpLink)?.setReadTimeout(0)

            val helloToken = authTokenForHello(role, psk)
            val roomId = RoomId.ofPsk(psk)
            val session = MessageSession(
                channel = channel,
                local = DeviceInfo(
                    role = role,
                    name = deviceName,
                    media = localMedia(),
                    id = localDeviceId,
                    authToken = helloToken,
                    signingKey = identity.publicKeyBase64(),
                ),
                scope = scope,
                identity = identity,
                roomId = roomId,
            )
            session.start()

            val ready = try {
                withTimeout(10.seconds) {
                    session.state.first {
                        it == MessageSessionState.Ready || it == MessageSessionState.Failed
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                // Не выдаём таймаут за неверный PSK: связь могла просто подвиснуть.
                throw java.io.IOException("Истекло время рукопожатия протокола", timeout)
            }
            if (ready != MessageSessionState.Ready) {
                throw ConnectionRejectedException("Несовместимая версия протокола или отказ собеседника")
            }

            if (role == Role.HOST) {
                // Пустой id не идентифицирует устройство: иначе первый же
                // одобренный «безымянный» гость открывал бы вход любому.
                val peerToken = session.peer.value?.authToken
                    ?.takeIf { it.length >= 32 }
                val alreadyApproved = peerToken != null && peerToken in approvedGuestTokens
                val peerKey = session.peer.value?.signingKey.orEmpty()
                val peerId = session.peer.value?.id.orEmpty()
                val knownKey = if (peerId.isNotBlank()) approvedDeviceKeys[peerId] else null
                // Ключ Keystore мог быть пересоздан: тот же секрет установки,
                // но другой ключ. Это не тихий reconnect — просим пользователя
                // подтвердить установку заново и обновляем привязку.
                val keyChanged = alreadyApproved &&
                    knownKey != null &&
                    peerKey.isNotBlank() &&
                    knownKey != peerKey
                if (keyChanged && peerToken != null) approvedGuestTokens.remove(peerToken)
                val silentReconnect = alreadyApproved && !keyChanged
                if (requireApproval && !silentReconnect) {
                    approvalMutex.withLock {
                        val decision = CompletableDeferred<Boolean>()
                        pendingApproval = decision
                        _joinRequest.value = JoinRequest(
                            peer = session.peer.value ?: DeviceInfo(role = Role.GUEST, name = "Гость"),
                        )
                        if (transport.participants.value.size <= 1) {
                            _status.value = ConnectionStatus.WaitingApproval
                        }
                        val decided = try {
                            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) {
                                // Ждём не только ответа пользователя, но и обрыва
                                // сессии: иначе мьютекс занят мёртвой попыткой и
                                // следующее подключение того же гостя стоит в очереди.
                                merge(
                                    flow<Boolean?> { emit(decision.await()) },
                                    session.state
                                        .filter {
                                            it == MessageSessionState.Closed ||
                                                it == MessageSessionState.Failed
                                        }
                                        .map { null as Boolean? },
                                ).first()
                            }
                        } finally {
                            pendingApproval = null
                            _joinRequest.value = null
                        }
                        if (decided == null) {
                            // Хост не успел ответить — это не отказ: гость
                            // должен повторить попытку, а не сдаться навсегда.
                            bestEffort { session.send(Bye(reason = "approval_timeout")) }
                            throw java.io.IOException("Хост не ответил на запрос подключения")
                        }
                        if (!decided) {
                            bestEffort { session.send(Bye(reason = "join_rejected")) }
                            throw ConnectionRejectedException("Подключение гостя отклонено")
                        }
                        if (peerToken != null) approvedGuestTokens.add(peerToken)
                        if (peerId.isNotBlank() && peerKey.isNotBlank()) {
                            approvedDeviceKeys[peerId] = peerKey
                        }
                    }
                }
                if (!isStillWanted()) {
                    // Комнату закрыли, пока шло рукопожатие: сообщаем гостю
                    // причину, иначе он будет вечно пытаться переподключиться.
                    bestEffort { session.send(Bye(reason = "room_closed")) }
                    throw ConnectionRejectedException("Комната закрыта")
                }
                if (session.state.value == MessageSessionState.Closed ||
                    session.state.value == MessageSessionState.Failed ||
                    session.peerClosed.value != null
                ) {
                    // Гость уже отключился (таймаут сети/закрыл приложение):
                    // не приветствуем мёртвую сессию — иначе на миг появится
                    // фантомный участник и «гость присоединился/покинул».
                    throw java.io.IOException("Сессия гостя закрылась до подтверждения")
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
                // Если попытка устарела, `attach()` снёс бы уже подключённую
                // новую сессию — поэтому проверяем актуальность прямо перед ним.
                if (!isStillWanted()) {
                    throw java.io.IOException("Попытка подключения устарела")
                }
                transport.attach(session)
                // Ждём дольше таймаута подтверждения у хоста: иначе гость
                // сдаётся раньше, чем хост успевает прислать Bye, и повторные
                // попытки встают в очередь за мёртвыми сессиями.
                val welcomed = withTimeoutOrNull(GUEST_WELCOME_TIMEOUT_MS) {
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
                    when (val reason = session.peerClosed.value) {
                        // Хост не успел подтвердить: это временная ситуация,
                        // гость должен повторить, а не считать комнату закрытой.
                        "approval_timeout" ->
                            throw java.io.IOException("Хост не подтвердил подключение вовремя")

                        null ->
                            // Хост не ответил вовремя — возможно, проблема сети.
                            throw java.io.IOException("Хост не подтвердил подключение")

                        else -> throw PeerClosedException(reason)
                    }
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
        closeJob?.cancel()
        closeJob = null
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
        RoomHistoryRepository.saveSessionAsync(role.name.lowercase(), payload)
    }

    private fun isTransientHandshakeError(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            if (current is java.io.IOException ||
                current is NoSuchElementException ||
                current is ClosedReceiveChannelException
            ) {
                return true
            }
            current = current.cause
        }
        val text = error.message.orEmpty()
        return text.contains("таймаут", ignoreCase = true) ||
            text.contains("закрыт", ignoreCase = true)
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

    /**
     * @return true, если ошибка Wi-Fi уже переведена в терминальный статус
     *         `Failed` и цикл подключения должен завершиться.
     */
    private fun failWifiIfNeeded(error: WifiSetupException, failures: Int): Boolean {
        val giveUp = WifiRetryPolicy.shouldGiveUp(error.kind, failures)
        if (isTransientWifiError(error) && !giveUp) return false
        if (giveUp) {
            DiagnosticsLog.add("гость: Wi-Fi недоступен $failures раз(а), автоповтор остановлен")
            // Исходная формулировка «сеть не найдена или пользователь
            // отклонил подключение» — техническая; в карточке ошибки
            // полезнее подсказка, что делать дальше.
            fail(
                WifiSetupException(
                    WIFI_GIVE_UP_MESSAGE,
                    error,
                    WifiErrorKind.NETWORK_UNAVAILABLE,
                ),
            )
        } else {
            fail(error)
        }
        return true
    }

    private fun handleGuestClose(reason: String, attemptGeneration: Int) {
        // Закрытие относится к уже неактуальной попытке — новую не трогаем.
        if (attemptGeneration != generation) return
        RoomHistoryRepository.clearLastSessionAsync()
        if (reason == "join_rejected") {
            setFailure(ConnectionFailureKind.JOIN_REJECTED, "Ведущий отклонил подключение")
        } else {
            val message = "Ведущий закрыл комнату"
            // Сначала ошибка, потом статус: наблюдатель status.first(RoomClosed)
            // должен видеть уже заполненную причину, а не null.
            _error.value = message
            _failure.value = ConnectionFailure(ConnectionFailureKind.ROOM_CLOSED, message)
            _status.value = ConnectionStatus.RoomClosed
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
        const val MAX_CONCURRENT_SESSIONS = 8
        const val HANDSHAKE_READ_TIMEOUT_MS = 10_000

        /**
         * Таймаут на первый кадр до аутентификации. Молчащий клиент не должен
         * держать слот 10 с: легальный гость шлёт INIT сразу после connect.
         */
        const val PREAUTH_FIRST_FRAME_TIMEOUT_MS = 2_000

        const val LIVENESS_INTERVAL_MS = 3_000L
        const val LIVENESS_TIMEOUT_MS = 9_000L
        const val LIVENESS_TIMEOUT_NANOS = LIVENESS_TIMEOUT_MS * 1_000_000L
        const val APPROVAL_TIMEOUT_MS = 60_000L

        // Заведомо больше APPROVAL_TIMEOUT_MS: гость должен дождаться Bye
        // о таймауте подтверждения и уйти в retry, а не оборвать сессию сам.
        const val GUEST_WELCOME_TIMEOUT_MS = 90_000L

        const val WIFI_GIVE_UP_MESSAGE =
            "Не удалось подключиться к сети комнаты. Проверьте, что точка доступа хоста рядом"
    }
}
