package dev.trainchat.connect

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.annotation.VisibleForTesting
import dev.trainchat.R
import dev.trainchat.chat.ConnectionTransport
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpServer
import dev.trainchat.net.WifiConnector
import dev.trainchat.net.WifiErrorKind
import dev.trainchat.net.WifiHotspotController
import dev.trainchat.net.WifiSetupException
import dev.trainchat.proto.Bye
import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Participant
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.proto.mediaSyncAllowed
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    private val transport: ConnectionTransport,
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
    private val sessionHistory: SessionHistory = SessionHistory.None,
) : ConnectionStateView {

    private val appContext = context.applicationContext

    private val authTokens = ConnectionAuthTokens(authToken)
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
        ::wifiInterfaceNames,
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
        authTokenForHello = authTokens::forHello,
        approvedGuests = { approvedGuests },
        peerApproval = peerApproval,
        approvalMutex = approvalMutex,
        setStatus = { _status.value = it },
    )

    private val _status = MutableStateFlow(ConnectionStatus.Idle)
    override val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _pairing = MutableStateFlow<PairingPayload?>(null)
    val pairing: StateFlow<PairingPayload?> = _pairing.asStateFlow()

    /**
     * Identity of this connection attempt instance. A new join/create gets a
     * fresh value even for the same room code; internal reconnect keeps it, so
     * stale notification actions cannot close a newly re-entered room.
     */
    private val _sessionInstanceId = MutableStateFlow<String?>(null)
    val sessionInstanceId: StateFlow<String?> = _sessionInstanceId.asStateFlow()

    /** Последний QR, с которым работали: нужен для истории комнат. */
    private val _lastPayload = MutableStateFlow<PairingPayload?>(null)
    override val lastPayload: StateFlow<PairingPayload?> = _lastPayload.asStateFlow()

    private val _peer = MutableStateFlow<DeviceInfo?>(null)
    override val peer: StateFlow<DeviceInfo?> = _peer.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    override val error: StateFlow<String?> = _error.asStateFlow()

    private val _failure = MutableStateFlow<ConnectionFailure?>(null)
    override val failure: StateFlow<ConnectionFailure?> = _failure.asStateFlow()

    val joinRequest: StateFlow<JoinRequest?> = peerApproval.current

    private val _localAddresses = MutableStateFlow<List<String>>(emptyList())
    val localAddresses: StateFlow<List<String>> = _localAddresses.asStateFlow()

    override val participants: StateFlow<List<Participant>>
        get() = transport.participants

    @Volatile
    private var roleOfSession: Role? = null

    /** Поколение попытки: ответы старых корутин не портят новое состояние. */
    @Volatile
    private var generation = 0

    override val isHost: Boolean
        get() = roleOfSession == Role.HOST

    /** Media advertised by the authenticated host-side peer with this id. */
    fun mediaForPeer(peerId: String): MediaInfo? = transport.mediaForPeer(peerId)

    fun hasCompatibleGuest(local: MediaInfo?): Boolean {
        val guests = participants.value.filterNot { it.isHost }
        return if (guests.isEmpty()) {
            mediaSyncAllowed(local, peer.value?.media)
        } else {
            guests.any { mediaSyncAllowed(local, mediaForPeer(it.id)) }
        }
    }

    /** Authenticated peer readiness requests for a fresh playback anchor. */
    val anchorRequests get() = transport.anchorRequests

    override val localParticipantId: String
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
        _sessionInstanceId.value = java.util.UUID.randomUUID().toString()
        roleOfSession = Role.HOST
        val attemptGeneration = generation
        job = scope.launch {
            val attempt = coroutineContext[kotlinx.coroutines.Job]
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

                    override fun fail(error: Throwable) = this@ConnectionManager.fail(error, attemptGeneration)

                    override fun hotspotLost(error: WifiSetupException) {
                        if (!isCurrent()) return
                        attempt?.cancel()
                        _lastPayload.value = null
                        fail(error, attemptGeneration)
                    }

                    // Isolate peer failures from the host accept loop. Cancellation still propagates.
                    @Suppress("TooGenericExceptionCaught")
                    override suspend fun onPeer(link: Link, psk: ByteArray, onHandshakeFinished: () -> Unit) {
                        try {
                            handleHostPeer(link, psk, attemptGeneration, onHandshakeFinished)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (rejected: ConnectionRejectedException) {
                            DiagnosticsLog.addFailure("хост: гость отклонён", rejected)
                        } catch (error: Exception) {
                            DiagnosticsLog.addFailure("хост: ошибка сессии", error)
                        }
                    }
                },
            )
        }
    }

    override fun join(payload: PairingPayload) = connectAsGuest(payload, manualHost = null)

    /** Резервный путь: адрес хоста введён вручную. */
    override fun joinAt(payload: PairingPayload, address: String) = connectAsGuest(payload, manualHost = address.trim())

    private fun connectAsGuest(payload: PairingPayload, manualHost: String?) {
        reset()
        _sessionInstanceId.value = java.util.UUID.randomUUID().toString()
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

                    override fun establishedAddress(address: String) {
                        if (isCurrent() && !payload.hasWifi) _lastPayload.value = payload.copy(hostAddress = address)
                    }

                    override fun onWifiFailure(
                        error: WifiSetupException,
                        failures: Int,
                    ): Boolean = failWifiIfNeeded(error, failures, attemptGeneration)

                    override fun onClosed(reason: CloseReason) = handleGuestClose(reason, attemptGeneration)

                    override fun closeChannel() = this@ConnectionManager.closeChannel()

                    override fun fail(error: Throwable) {
                        this@ConnectionManager.fail(error, attemptGeneration)
                    }

                    override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
                        val psk = payload.psk()
                        return finishConnection(link, psk, Role.GUEST, attemptGeneration, {
                            isCurrent() && roleOfSession == Role.GUEST
                        }, onEstablished)
                    }
                },
            )
        }
    }

    override fun setLocalReady(ready: Boolean) {
        transport.setLocalReady(ready)
    }

    /** Ответ хоста на запрос гостя. */
    fun approveJoin(accepted: Boolean) {
        peerApproval.decide(accepted)
    }

    /** Ответ именно на показанный запрос: устаревший диалог не решает за текущий. */
    fun approveJoin(request: JoinRequest, accepted: Boolean) {
        peerApproval.decide(request, accepted)
    }

    /**
     * Пользовательское закрытие комнаты: сначала отправляем собеседнику `Bye`,
     * чтобы он не пытался переподключаться к уже закрытой комнате.
     */
    override fun closeRoom() {
        generation++
        val attemptGeneration = generation
        sessionHistory.clearLastSessionAsync()
        roleOfSession?.let { role ->
            DiagnosticsLog.add("комната: закрытие (${role.name})")
        }
        closeJob?.cancel()
        // Give the send time to finish, but bound teardown if a peer stalls.
        closeJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(1_000L) {
                bestEffort { transport.send(Bye(reason = CloseReason.RoomClosed)) }
            }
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
        sessionHistory.clearLastSessionAsync()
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
        preAuthLimiter.reset()
        approvedGuests = java.util.concurrent.ConcurrentHashMap()
        tcpServer?.close()
        tcpServer = null
        hotspot.stop()
        wifiConnector.release()
        transport.closeAll()
        closeChannel()

        peerApproval.cancel()
        _pairing.value = null
        // Завершённая/закрытая сессия больше не является активной попыткой:
        // экран «Присоединиться» не должен подставлять payload прошлой комнаты.
        _lastPayload.value = null
        _peer.value = null
        _localAddresses.value = emptyList()
        roleOfSession = null
        _sessionInstanceId.value = null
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
    internal fun setStatusForTest(status: ConnectionStatus) {
        _status.value = status
    }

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
    internal fun generationForTest(): Int = generation

    @VisibleForTesting
    internal fun failForTest(error: Throwable, attemptGeneration: Int? = null) = fail(error, attemptGeneration)

    @VisibleForTesting
    internal fun peerJobCountForTest(): Int = synchronized(peerJobs) { peerJobs.size }

    @VisibleForTesting
    internal fun preAuthSlotCountForTest(): Int = preAuthLimiter.activeCount()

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
        var joined = false
        var liveness: Job? = null
        var peerWatch: Job? = null
        try {
            established = try {
                establishment.establish(
                    link = link,
                    psk = psk,
                    role = Role.HOST,
                    isStillWanted = { attemptGeneration == generation && roleOfSession == Role.HOST },
                    onHandshakeFinished = onHandshakeFinished,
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
            val rejection = transport.tryAttachHostPeer(session, announce = false)
            if (rejection != null) {
                bestEffort { session.send(Bye(reason = rejection)) }
                val reason = if (rejection == CloseReason.IdentityConflict) {
                    "Устройство с таким id уже подключено"
                } else {
                    "Несовместимые версии чата у гостей комнаты"
                }
                throw ConnectionRejectedException(reason)
            }
            // Гость может отправить первое сообщение сразу после Welcome.
            // К этому моменту транспорт хоста уже подписан на сессию.
            session.send(Welcome(deviceName = deviceName.take(32), media = localMedia()))
            // Состав отправляем строго после Welcome: гость принимает
            // RoomParticipants только после Welcome (и буферизует ранний кадр).
            transport.publishParticipants()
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
            transport.broadcastSystem(dev.trainchat.proto.SystemEventKind.Join, session.peer.value?.name)
            joined = true
            DiagnosticsLog.add("хост: участник подключён")

            liveness = scope.launch(kotlinx.coroutines.Dispatchers.IO) { runLivenessLoop(link, session) }
            session.state.first {
                it == MessageSessionState.Closed || it == MessageSessionState.Failed
            }
        } finally {
            // disconnect() cancels peer jobs: teardown must still close the
            // session, channel (zero keys) and host socket so a silent peer
            // cannot keep FDs/resources alive forever.
            withContext(NonCancellable) {
                liveness?.cancel()
                // Коллектор `session.peer` живёт в общем scope приложения;
                // без отмены при каждом реконнекте оставался бы мёртвый
                // collector и сама сессия до конца жизни процесса.
                peerWatch?.cancel()
                val closeReason = established?.session?.peerClosed?.value
                bestEffort { link.close() }
                established?.let { active ->
                    val removed = transport.remove(active.session)
                    // Поздний finally старой хост-попытки не должен рассылать
                    // «гость вышел» участникам уже новой комнаты. Leave шлём
                    // только тому, кто реально вошёл в состав (Join был выше).
                    if (attemptGeneration == generation && joined && removed) {
                        transport.broadcastSystem(dev.trainchat.proto.SystemEventKind.Leave, active.session.peer.value?.name)
                    }
                    bestEffort { active.session.close() }
                    bestEffort { active.channel.close() }
                }
                if (attemptGeneration == generation && roleOfSession == Role.HOST) {
                    // Попытка без установленной сессии (битый PSK и т.п.) не владеет
                    // слотом пира: не пересоздаём _peer подключённого гостя из ростера,
                    // иначе теряются media/signingKey. У завершённой сессии берём
                    // DeviceInfo действующего пира из его сессии.
                    if (established != null) {
                        val remainingGuest = transport.participants.value.firstOrNull { !it.isHost }
                        _peer.value = remainingGuest?.let {
                            transport.peerInfo(it.id) ?: DeviceInfo(role = Role.GUEST, name = it.name, id = it.id)
                        }
                    }
                    if (transport.participants.value.size <= 1) {
                        val noOtherPeerJobs = synchronized(peerJobs) { peerJobs.size <= 1 }
                        if (closeReason == CloseReason.RoomClosed && noOtherPeerJobs) {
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
        onEstablished: () -> Unit = {},
    ): CloseReason? {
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
            onEstablished()
            _status.value = ConnectionStatus.Connected
            if (isStillWanted()) saveSession(role, stage = "connected")
            DiagnosticsLog.add("соединение установлено")

            liveness = scope.launch(kotlinx.coroutines.Dispatchers.IO) { runLivenessLoop(link, session) }
            session.state.first {
                it == MessageSessionState.Closed || it == MessageSessionState.Failed
            }
            return session.peerClosed.value
        } finally {
            withContext(NonCancellable) {
                liveness?.cancel()
                peerWatch?.cancel()
                closeEstablished(established)
                bestEffort { link.close() }
            }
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

    private fun saveSession(role: Role, stage: String = "connected") {
        val payload = if (role == Role.HOST) _pairing.value else _lastPayload.value
        if (payload == null) return
        sessionHistory.saveSessionAsync(role.name.lowercase(), payload, stage)
    }

    /** Use OS-reported names when OEM Wi-Fi interfaces do not follow common naming patterns. */
    @Suppress("DEPRECATION") // This synchronous snapshot must include non-default local Wi-Fi networks.
    private fun wifiInterfaceNames(): Set<String> {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return emptySet()
        return manager.allNetworks.mapNotNull { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return@mapNotNull null
            manager.getLinkProperties(network)?.interfaceName
        }.toSet()
    }

    /**
     * @return true, если ошибка Wi-Fi уже переведена в терминальный статус
     *         `Failed` и цикл подключения должен завершиться.
     */
    private fun failWifiIfNeeded(error: WifiSetupException, failures: Int, attemptGeneration: Int): Boolean {
        val giveUp = ConnectionFailurePolicy.shouldGiveUp(error, failures)
        if (ConnectionFailurePolicy.isTransientWifiError(error) && !giveUp) return false
        if (giveUp) {
            DiagnosticsLog.add("гость: Wi-Fi недоступен $failures раз(а), автоповтор остановлен")
            // Исходная формулировка «сеть не найдена или пользователь
            // отклонил подключение» — техническая; в карточке ошибки
            // полезнее подсказка, что делать дальше.
            fail(
                WifiSetupException(
                    appContext.getString(R.string.connection_wifi_give_up),
                    error,
                    WifiErrorKind.NETWORK_UNAVAILABLE,
                ),
                attemptGeneration,
            )
        } else {
            fail(error, attemptGeneration)
        }
        return true
    }

    private fun handleGuestClose(reason: CloseReason, attemptGeneration: Int) {
        // Закрытие относится к уже неактуальной попытке — новую не трогаем.
        if (attemptGeneration != generation) return
        sessionHistory.clearLastSessionAsync()
        if (reason == CloseReason.IdentityConflict) {
            setFailure(
                ConnectionFailureKind.HANDSHAKE,
                appContext.getString(R.string.connection_handshake_failed),
            )
        } else if (reason == CloseReason.JoinRejected) {
            setFailure(
                ConnectionFailureKind.JOIN_REJECTED,
                appContext.getString(R.string.connection_join_rejected_by_host),
            )
        } else {
            val message = appContext.getString(R.string.connection_room_closed_by_host)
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

    private fun fail(error: Throwable, attemptGeneration: Int? = null) {
        if (error is CancellationException) throw error
        if (attemptGeneration != null && attemptGeneration != generation) return
        generation++
        val kind = ConnectionFailurePolicy.classify(error)
        // Тексты ConnectionRejectedException захардкожены (часто русские, для диагностики);
        // на карточку ошибки — локализованный ресурс, иначе EN-локаль показывает русский.
        val message = when (error) {
            is ConnectionRejectedException -> appContext.getString(R.string.connection_handshake_failed)
            is ProtocolHandshakeTimeoutException -> appContext.getString(R.string.connection_handshake_timeout)
            is WifiSetupException -> {
                DiagnosticsLog.addFailure("ошибка Wi-Fi [${error.kind}]", error)
                appContext.getString(ConnectionFailurePolicy.wifiFailureMessageRes(error.kind))
            }
            else -> {
                // Raw technical text stays in diagnostics only; user-facing
                // cards always show a localized resource for the failure kind.
                DiagnosticsLog.addFailure("ошибка [$kind]", error)
                appContext.getString(R.string.connection_failed_generic)
            }
        }
        setFailure(kind = kind, message = message)
        // A terminal failure must release pending handshakes as well as the
        // attached session. Keep Failed visible and leave the last payload for retry.
        val peersToCancel = synchronized(peerJobs) { peerJobs.toList() }
        peersToCancel.forEach { it.cancel() }
        peerJobs.clear()
        preAuthLimiter.reset()
        approvedGuests = java.util.concurrent.ConcurrentHashMap()
        tcpServer?.close()
        tcpServer = null
        hotspot.stop()
        wifiConnector.release()
        transport.closeAll()
        closeChannel()
        peerApproval.cancel()
        _pairing.value = null
        _localAddresses.value = emptyList()
    }
}
