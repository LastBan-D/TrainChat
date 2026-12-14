package dev.trainchat.connect

import android.content.Context
import android.net.Network
import androidx.annotation.VisibleForTesting
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpServer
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
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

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
    private val localAddressEntries: () -> List<LocalAddresses.Entry> = LocalAddresses::entries,
) {

    private val appContext = context.applicationContext

    /** Явно переданный токен: используется как есть, без привязки к комнате. */
    private val explicitAuthToken: String? = authToken.takeIf { it.isNotBlank() }

    /** Секрет установки: из него выводится токен, который шлёт гость в Hello. */
    private val localAuthToken: String = explicitAuthToken ?: SettingsStore.installToken()
    private val backoff = BackoffPolicy()
    private val hotspot = WifiHotspotController(appContext)
    private val wifiConnector = WifiConnector(appContext)
    private val approvalMutex = Mutex()
    private val peerApproval = PeerApproval()
    private val sessionHandshake = SessionHandshake(scope, identity)

    private var job: Job? = null
    private var closeJob: Job? = null
    private var secure: SecureChannel? = null
    private var messages: MessageSession? = null
    private var tcpServer: TcpServer? = null

    /** Сессии гостей на хосте: при закрытии комнаты их нужно отменить. */
    private val peerJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())

    /**
     * Лимит соединений до проверки PSK: без него клиент из локальной сети
     * занимал бы все слоты и комната была бы недоступна легальным гостям.
     */
    private val preAuthLimiter = PreAuthLimiter()
    private val hostServer = HostServer(
        scope,
        deviceName,
        hotspot,
        localAddressEntries,
        backoff,
        peerJobs,
        preAuthLimiter,
        identity::publicKeyBase64,
    )

    // Одобрение действует в пределах текущего хостинга.
    @Volatile
    private var approvedGuests = java.util.concurrent.ConcurrentHashMap<String, ApprovedGuest>()

    private val establishment = ConnectionEstablishment(
        scope = scope,
        transport = transport,
        handshake = sessionHandshake,
        deviceName = deviceName,
        localDeviceId = localDeviceId,
        identity = identity,
        localMedia = localMedia,
        requireApproval = requireApproval,
        authTokenForHello = ::authTokenForHello,
        approvedGuests = { approvedGuests },
        peerApproval = peerApproval,
        approvalMutex = approvalMutex,
        setStatus = { _status.value = it },
    )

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

    val joinRequest: StateFlow<JoinRequest?> = peerApproval.current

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
            hostServer.run(
                createHotspot,
                restore,
                port,
                bindHost,
                object : HostServer.Lifecycle {
                    override fun isCurrent(): Boolean = attemptGeneration == generation

                    override fun status(status: ConnectionStatus) {
                        _status.value = status
                    }

                    override fun addresses(addresses: List<String>) {
                        _localAddresses.value = addresses
                    }

                    override fun server(server: TcpServer) {
                        tcpServer = server
                    }

                    override fun room(payload: PairingPayload) {
                        _pairing.value = payload
                        _lastPayload.value = payload
                        saveSession(Role.HOST, stage = "hosting")
                    }

                    override fun fail(error: Throwable) = this@ConnectionManager.fail(error)

                    override suspend fun onPeer(link: Link, psk: ByteArray, onHandshakeFinished: () -> Unit) {
                        handleHostPeer(link, psk, attemptGeneration, onHandshakeFinished)
                    }
                },
            )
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
            GuestConnector(wifiConnector, backoff, openLink).run(
                payload,
                manualHost,
                object : GuestConnector.Lifecycle {
                    override fun isCurrent(): Boolean = attemptGeneration == generation

                    override fun status(status: ConnectionStatus) {
                        _status.value = status
                    }

                    override fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean = failWifiIfNeeded(error, failures)

                    override fun onClosed(reason: String) = handleGuestClose(reason, attemptGeneration)

                    override fun closeChannel() = this@ConnectionManager.closeChannel()

                    override fun fail(error: Throwable) = this@ConnectionManager.fail(error)

                    override suspend fun onConnected(link: Link): String? {
                        val psk = payload.psk()
                        return finishConnection(link, psk, Role.GUEST, attemptGeneration) {
                            isCurrent() && roleOfSession == Role.GUEST
                        }
                    }
                },
            )
        }
    }

    fun setLocalReady(ready: Boolean) {
        transport.setLocalReady(ready)
    }

    /** Ответ хоста на запрос гостя. */
    fun approveJoin(accepted: Boolean) {
        peerApproval.decide(accepted)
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
        approvedGuests = java.util.concurrent.ConcurrentHashMap()
        tcpServer?.close()
        tcpServer = null
        hotspot.stop()
        wifiConnector.release()
        transport.closeAll()
        closeChannel()

        peerApproval.cancel()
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
                establishment.establish(
                    link = link,
                    psk = psk,
                    role = Role.HOST,
                    isStillWanted = { attemptGeneration == generation && roleOfSession == Role.HOST },
                )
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
            // Гость может отправить первое сообщение сразу после Welcome.
            // К этому моменту транспорт хоста уже подписан на сессию.
            session.send(Welcome(deviceName = deviceName.take(32), media = localMedia()))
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

            liveness = scope.launch { runLivenessLoop(scope, link, session) }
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
            established = establishment.establish(
                link = link,
                psk = psk,
                role = role,
                isStillWanted = isStillWanted,
                pinnedHostSigningKey = if (role == Role.GUEST) {
                    _lastPayload.value?.hostSigningKey
                } else {
                    null
                },
            )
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
            if (isStillWanted()) saveSession(role, stage = "connected")
            DiagnosticsLog.add("подключено: ${session.peer.value?.name ?: "собеседник"}")

            liveness = scope.launch { runLivenessLoop(scope, link, session) }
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

    private fun saveSession(role: Role, stage: String = "connected") {
        val payload = if (role == Role.HOST) _pairing.value else _lastPayload.value
        if (payload == null) return
        RoomHistoryRepository.saveSessionAsync(role.name.lowercase(), payload, stage)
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

        const val WIFI_GIVE_UP_MESSAGE =
            "Не удалось подключиться к сети комнаты. Проверьте, что точка доступа хоста рядом"
    }
}
