package dev.trainchat.di

import android.content.Context
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.chat.ChatMessageSigning
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.HistoryIssue
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.AndroidKeyStoreDeviceIdentity
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MediaPreparationCoordinator
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.notify.NotificationActionGateway
import dev.trainchat.service.ChatSyncService
import dev.trainchat.sync.SyncEngine
import dev.trainchat.util.bestEffort
import java.util.UUID
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Ручная сборка зависимостей — пока без Hilt.
 *
 * Здесь живут: репозиторий чата, сменный транспорт, менеджер соединения
 * и координатор уведомлений. Всё создаётся один раз при старте приложения.
 */
class AppGraph internal constructor() {

    private var initialized = false
    internal val notificationProcessToken = UUID.randomUUID().toString()

    val isInitialized: Boolean get() = initialized

    private val _openChatEvents = MutableStateFlow(0)
    val openChatEvents: StateFlow<Int> = _openChatEvents.asStateFlow()

    private val _pendingOpenChat = MutableStateFlow(false)
    val pendingOpenChat: StateFlow<Boolean> = _pendingOpenChat.asStateFlow()

    /** Notification tap received before initialization completed (recovery screen Retry). */
    @Volatile
    private var deferredOpenChat = false

    private lateinit var scope: CoroutineScope
    private lateinit var notifications: ChatNotificationCoordinator
    private lateinit var appContext: Context
    private var lifecycleBindings: AppLifecycleBindings? = null

    /**
     * Токены текущих picker-probe по URI: выбор A → B и возврат к A через
     * библиотеку не должен отменять SHA A, но повторный picker A — должен.
     */
    private val pickerProbeTokens = MovieProbeTokens()

    /** URI, для которых уже идёт фоновый SHA: не запускаем второй. */
    private val shaProbes = ShaProbeGuard()

    /** Выбор фильма и SHA-256 вынесены из графа (см. [MovieSelectionCoordinator]). */
    private lateinit var movieSelection: MovieSelectionCoordinator

    lateinit var chat: ChatRepository
        private set

    lateinit var transport: SwitchableTransport
        private set

    lateinit var connection: ConnectionManager
        private set

    lateinit var sync: SyncEngine
        private set

    private lateinit var syncCoordinator: SyncCoordinator

    /** Test seam: invoked once per initialization attempt before graph publication. */
    @androidx.annotation.VisibleForTesting
    internal var initAttemptHook: (() -> Unit)? = null

    @Suppress("TooGenericExceptionCaught")
    fun init(context: Context) {
        if (initialized) return
        stopLifecycleBindings()
        // initialized = true — только последняя строка init: при сбое (Keystore,
        // запись настроек) повторный init не должен считать граф готовым.
        // Повтор после позднего сбоя: гасим scope прежней попытки, чтобы её
        // коллекторы не дублировали работу новой.
        if (::scope.isInitialized) scope.cancel()
        initialized = false
        try {
            initGraph(context)
            initialized = true
            if (deferredOpenChat) {
                deferredOpenChat = false
                _openChatEvents.value += 1
            }
        } catch (error: Throwable) {
            // Неуспешная попытка не оставляет работающих коллекторов и не
            // публикует частично собранный граф.
            if (::scope.isInitialized) scope.cancel()
            stopLifecycleBindings()
            initialized = false
            throw error
        }
    }

    @androidx.annotation.VisibleForTesting
    internal fun resetForTests() {
        stopLifecycleBindings()
        if (::scope.isInitialized) scope.cancel()
        if (::connection.isInitialized) runCatching { connection.disconnect() }
        initialized = false
        initAttemptHook = null
        deferredOpenChat = false
    }

    private fun stopLifecycleBindings() {
        lifecycleBindings?.stop()
        lifecycleBindings = null
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun initGraph(context: Context) {
        val appContext = context.applicationContext
        this.appContext = appContext
        SettingsStore.init(appContext)
        mediaLibraryStore.initAsync(appContext, SettingsStore.movieUri)
        // Keystore + файл истории комнат читаются в IO-акторе, не на Main.
        RoomHistoryRepository.initAsync(appContext)
        // Одна упавшая корутина не должна молча уносить приложение:
        // пишем причину в диагностику, остальные задачи продолжают работу.
        val crashHandler = CoroutineExceptionHandler { _, error ->
            DiagnosticsLog.addFailure("необработанная ошибка корутины", error)
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashHandler)
        initAttemptHook?.invoke()
        movieSelection = MovieSelectionCoordinator(appContext, scope, pickerProbeTokens, shaProbes)
        val deviceName = Build.MODEL ?: "Android"
        // Стабильный id установки: без него после перезапуска собеседник
        // считал бы устройство новым и отвергал правки старых сообщений.
        val deviceId = SettingsStore.installDeviceId()

        movieSelection.restoreLastMovie()

        transport = SwitchableTransport(scope, pairedRoom = true) { MovieSelectionStore.info.value }
        transport.configureLocal(deviceId, deviceName)
        val identity = AndroidKeyStoreDeviceIdentity
        chat = ChatRepository(
            transport = transport,
            scope = scope,
            store = EncryptedMessageStore(appContext),
            localId = deviceId,
            localName = deviceName,
            identity = identity,
            expectedRoom = ::requestedChatRoom,
            isConnected = {
                ::connection.isInitialized && connection.status.value == ConnectionStatus.Connected
            },
            systemText = { kind, actor ->
                val name = actor ?: appContext.getString(dev.trainchat.R.string.system_actor_fallback)
                when (kind) {
                    dev.trainchat.proto.SystemEventKind.Join ->
                        appContext.getString(dev.trainchat.R.string.system_join, name)
                    dev.trainchat.proto.SystemEventKind.Leave ->
                        appContext.getString(dev.trainchat.R.string.system_leave, name)
                    dev.trainchat.proto.SystemEventKind.Play ->
                        appContext.getString(dev.trainchat.R.string.system_play, name)
                    dev.trainchat.proto.SystemEventKind.Pause ->
                        appContext.getString(dev.trainchat.R.string.system_pause, name)
                    else -> ""
                }
            },
            currentPeerKey = {
                if (::connection.isInitialized) connection.peer.value?.let(::peerQueueKey) else null
            },
            signingRoomId = ::requestedSigningRoom,
        )
        chat.start()

        connection = ConnectionManager(
            context = appContext,
            scope = scope,
            deviceName = deviceName,
            localDeviceId = deviceId,
            identity = identity,
            transport = transport,
            sessionHistory = RoomHistoryRepository,
            localMedia = {
                val player = PlaybackController.peek()
                val uri = MovieSelectionStore.uri.value?.toString()
                if (PlaybackController.isPreparedFor(player, uri, MovieSelectionStore.contentGeneration.value)) {
                    MovieSelectionStore.info.value
                } else {
                    null
                }
            },
            requireApproval = true,
        )

        // История чата привязана к комнате: как только появляется QR
        // (хост) или гость входит по нему, комната становится текущей,
        // и чужая история из прошлого раза не показывается.
        scope.launch {
            connection.lastPayload.collect { payload ->
                val roomId = payload?.let { runCatching { RoomId.of(it) }.getOrNull() }
                if (roomId != null) {
                    chat.switchRoom(roomId)
                    if (connection.status.value == ConnectionStatus.Connected) chat.retryPendingDeletes()
                }
                // Хост эмитит Hosting до создания payload: раннее уведомление
                // несло бы чужой/пустой id сессии. Обновляем сервис с реальным id.
                if (roomId != null &&
                    connection.status.value !in setOf(
                        ConnectionStatus.Idle,
                        ConnectionStatus.RoomClosed,
                        ConnectionStatus.Failed,
                    )
                ) {
                    startService(connection.status.value)
                }
            }
        }

        val syncSigning = ChatMessageSigning(identity) {
            requestedSigningRoom().ifBlank { requestedChatRoom().orEmpty() }
        }
        // Хост с разнородными по версии гостями переподписывает исходящие
        // кадры под домен конкретного пира (legacy 2.4.0/2.4.1 vs 256-бит).
        transport.configureResigner { message, domain -> syncSigning.resign(message, domain) }
        sync = SyncEngine(
            transport = transport,
            scope = scope,
            isHost = { connection.isHost },
            audioOffsetMs = { SettingsStore.audioOffsetMs },
            powerSaving = { SettingsStore.powerSaving },
            playbackActiveProvider = { playbackIntent(PlaybackController.peek()) },
            localId = { deviceId },
            commandContext = { Triple(currentSessionId(), MovieSelectionStore.contentGeneration.value, connection.status.value) },
            signCommand = { syncSigning.sign(it) },
        )
        syncCoordinator = SyncCoordinator(scope, connection, sync).also { it.start() }
        MediaPreparationCoordinator(
            scope = scope,
            isConnected = { connection.status.value == ConnectionStatus.Connected },
            markPlayed = { mediaLibraryStore.markPlayed(it) },
            resumePosition = { uri, revision -> SettingsStore.resumePosition(uri, revision) },
            saveResumePosition = { uri, revision, position -> SettingsStore.setResumePosition(uri, position, revision) },
            resumePositionFor = { uri, revision, sha256, migrateLegacy ->
                SettingsStore.resumePosition(uri, revision, sha256, migrateLegacy)
            },
            saveResumePositionFor = { uri, revision, sha256, position ->
                SettingsStore.setResumePosition(uri, position, revision, sha256)
            },
        ).start()
        scope.launch {
            PlaybackController.player.collectLatest { player ->
                if (player == null) return@collectLatest
                bindPlaybackSyncEvents(player, connection, sync, connection::hasCompatibleGuest)
            }
        }

        scope.launch {
            PlaybackController.player.collectLatest { player ->
                if (player == null) return@collectLatest
                val playing = MutableStateFlow(player.isPlaying)
                val listener = object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        playing.value = isPlaying
                    }
                }
                player.addListener(listener)
                try {
                    savePlaybackProgressWhileActive(playing, PlaybackController::saveProgress)
                } finally {
                    player.removeListener(listener)
                }
            }
        }

        notifications = ChatNotificationCoordinator(
            context = appContext,
            repository = chat,
            scope = scope,
            peerName = { connection.peer.value?.name },
            processToken = notificationProcessToken,
            sessionInstanceId = ::currentSessionId,
        )
        notifications.start()
        NotificationActionGateway.register(
            reply = ::sendFromNotification,
            disconnect = ::disconnectFromNotification,
        )
        // Отменяем message-уведомление при завершении/закрытии/смене сессии:
        // устаревший быстрый ответ из него всё равно будет отклонён по session id.
        scope.launch {
            connection.status.collect { status ->
                if (status == ConnectionStatus.Connected) {
                    chat.retryPendingDeletes()
                } else if (status == ConnectionStatus.Idle ||
                    status == ConnectionStatus.RoomClosed ||
                    status == ConnectionStatus.Failed
                ) {
                    notifications.onSessionEnded()
                }
            }
        }

        // Смена фильма должна сразу обновлять данные у собеседника: иначе
        // предупреждение «Файлы отличаются» остаётся от старого выбора.
        // A replacement at the same URI waits until the player has prepared the new
        // verified content generation before the room sees a matching fingerprint.
        scope.launch {
            var advertisement = MediaAdvertisement()
            // Статус — пятый вход combine: медиа, подготовленное до Connected
            // (во время одобрения), публикуется при переходе в Connected, а не теряется.
            kotlinx.coroutines.flow.combine(
                MovieSelectionStore.info,
                MovieSelectionStore.uri,
                MovieSelectionStore.contentGeneration,
                PlaybackController.preparedContent,
                connection.status,
            ) { info, uri, generation, _, status -> Triple(info, uri, generation) to status }.collect { (triple, status) ->
                val (info, uri, generation) = triple
                val player = PlaybackController.peek()
                val readyToAdvertise = player != null &&
                    uri != null &&
                    PlaybackController.isPreparedFor(player, uri.toString(), generation)
                if (status != ConnectionStatus.Connected) {
                    advertisement = MediaAdvertisement()
                    return@collect
                }
                val update = advertisement.next(readyToAdvertise, info, connection.isHost, deviceId) ?: return@collect
                if (!readyToAdvertise) sync.invalidateRemoteAnchor()
                bestEffort { transport.send(syncSigning.sign(update)) }
            }
        }

        ConnectionObserver(scope, connection, chat, sync, ::startService, ::stopService).start()
        val processLifecycle = ProcessLifecycleOwner.get().lifecycle
        lifecycleBindings = AppLifecycleBindings(
            lifecycle = processLifecycle,
            backgroundPause = BackgroundPauseController(
                sync = sync,
                player = { PlaybackController.peek() },
                settingEnabled = { SettingsStore.pauseInBackground },
                lifecycle = processLifecycle,
            ),
        ) {
            connection.joinRequest.value?.let {
                DiagnosticsLog.add("подключение отклонено: подтверждение доступно только на экране")
                connection.approveJoin(it, false)
            }
        }.also { it.start() }
        scope.launch {
            connection.joinRequest.collect { request ->
                val appIsVisible = ProcessLifecycleOwner.get().lifecycle.currentState
                    .isAtLeast(Lifecycle.State.STARTED)
                if (request != null && !appIsVisible) {
                    DiagnosticsLog.add("подключение отклонено: подтверждение доступно только на экране")
                    connection.approveJoin(request, false)
                }
            }
        }
    }

    private fun startService(status: ConnectionStatus) {
        // Avoid racing startForegroundService against immediate stopService on permission denial.
        val opening = status == ConnectionStatus.StartingBle || status == ConnectionStatus.Searching
        if (opening && !UiBlePermissions.allGranted(appContext)) return
        // На Android 12+ запуск FGS из фона может быть запрещён системой.
        // Это не должно убивать подписку на статусы и синхронизацию.
        runCatching {
            ChatSyncService.start(appContext, status, currentSessionId())
        }.onFailure {
            DiagnosticsLog.addFailure("сервис: запуск отклонён системой", it)
        }
    }

    private fun stopService() {
        runCatching { ChatSyncService.stop(appContext) }
    }

    suspend fun applyRemoteState(player: ExoPlayer) = syncCoordinator.applyRemoteState(player)

    fun requestOpenChat() {
        if (!initialized) {
            // Keep the request across the startup-recovery Retry instead of
            // silently dropping the notification tap.
            deferredOpenChat = true
            return
        }
        _openChatEvents.value += 1
    }

    /**
     * Re-post the foreground-service notification after POST_NOTIFICATIONS is
     * granted or on resume: Android 13+ does not show an FGS notification that
     * was started before the permission existed until the service is restarted.
     */
    fun refreshSessionNotification() {
        if (!initialized) return
        val status = connection.status.value
        if (status == ConnectionStatus.Idle ||
            status == ConnectionStatus.RoomClosed ||
            status == ConnectionStatus.Failed
        ) {
            return
        }
        startService(status)
    }

    /** Событие перехода в чат одноразовое: после обработки счётчик сбрасывается. */
    fun consumeOpenChat(tick: Int) {
        if (_openChatEvents.value == tick) _openChatEvents.value = 0
    }

    fun markPendingOpenChat(pending: Boolean) {
        _pendingOpenChat.value = pending
    }

    /** Чат готов к показу только при активной комнате и загруженной истории. */
    fun isChatSessionReady(): Boolean {
        if (!initialized) return false
        val status = connection.status.value
        val room = chat.historyRoom.value
        return (status == ConnectionStatus.Connected || status == ConnectionStatus.Reconnecting) &&
            room != null &&
            chat.isChatReady()
    }

    /** Досчитать SHA-256 выбранного фильма (см. [MovieSelectionCoordinator]). */
    fun ensureMovieSha(uri: android.net.Uri) {
        if (!initialized) return
        movieSelection.ensureMovieSha(uri)
    }

    /** Выбор фильма через системный picker (см. [MovieSelectionCoordinator]). */
    fun selectPickedMovie(uri: android.net.Uri, onSelected: () -> Unit = {}) {
        if (!initialized) return
        movieSelection.selectPickedMovie(uri, onSelected)
    }

    fun selectLibraryMovie(
        uri: android.net.Uri,
        name: String?,
        info: dev.trainchat.proto.MediaInfo?,
        contentRevision: String?,
    ) {
        if (!initialized) return
        movieSelection.selectLibraryMovie(uri, name, info, contentRevision)
    }

    fun syncSelectedMovie(
        uri: android.net.Uri,
        name: String?,
        info: dev.trainchat.proto.MediaInfo?,
        contentRevision: String?,
    ) {
        if (!initialized) return
        movieSelection.syncSelectedMovie(uri, name, info, contentRevision)
    }

    fun releaseMovieGrantUnlessSelected(uri: String) {
        if (!initialized) return
        movieSelection.releaseGrantUnlessSelected(uri)
    }

    /**
     * Отключение по кнопке в постоянном уведомлении. closeRoom отправляет
     * собеседнику Bye, поэтому сессия завершается у обеих сторон.
     */
    fun disconnectFromNotification(sessionId: String? = null) {
        if (!initialized) return
        val current = currentSessionId()
        val inactive = connection.status.value in setOf(
            ConnectionStatus.Idle,
            ConnectionStatus.RoomClosed,
            ConnectionStatus.Failed,
        )
        if (!isCurrentNotificationSession(sessionId, current, inactive)) {
            DiagnosticsLog.add("уведомление: устаревшее отключение отклонено")
            return
        }
        DiagnosticsLog.add("уведомление: отключение из шторки")
        connection.closeRoom()
    }

    /** Identity of the connected peer for queue ownership (device + signing key). */
    private fun peerQueueKey(peer: dev.trainchat.proto.DeviceInfo): String = "${peer.id}|${peer.signingKey}"

    /**
     * Id экземпляра текущей сессии для действий уведомления. Меняется при
     * каждом новом входе/создании комнаты (даже с тем же кодом) и стабилен
     * во время reconnect; чужой/устаревший id действие отклоняет.
     */
    private fun currentSessionId(): String? = if (::connection.isInitialized) {
        connection.sessionInstanceId.value
    } else {
        null
    }

    /** Быстрый ответ из уведомления. */
    @Suppress("LongParameterList", "ComplexCondition")
    fun sendFromNotification(
        roomId: String,
        processToken: String,
        sessionInstanceId: String?,
        text: String,
        onResult: (Boolean) -> Unit = {},
    ) {
        val status = if (::connection.isInitialized) connection.status.value else ConnectionStatus.Idle
        val inactive = status == ConnectionStatus.Idle ||
            status == ConnectionStatus.RoomClosed ||
            status == ConnectionStatus.Failed
        val owner = if (initialized) connection.peer.value?.let(::peerQueueKey) else null
        if (!initialized ||
            owner == null ||
            !dev.trainchat.notify.NotificationReplyContext.isCurrentProcess(
                processToken,
                "$notificationProcessToken|$owner",
            ) ||
            roomId.isBlank() ||
            !isCurrentNotificationSession(sessionInstanceId, currentSessionId(), inactive) ||
            status != ConnectionStatus.Connected ||
            !chat.isChatReady() ||
            chat.currentRoomId != roomId
        ) {
            DiagnosticsLog.add("уведомление: устаревший быстрый ответ отклонён")
            onResult(false)
            return
        }
        scope.launch {
            // Не обрываем ожидание таймером: ранний onResult(false) при живом
            // send давал дубль после позднего успеха. Задача живёт до результата
            // и сама снимает только своё уведомление (см. dispatchNotificationReply).
            val sent = runCatching {
                if (connection.peer.value?.let(::peerQueueKey) != owner || currentSessionId() != sessionInstanceId) return@runCatching null
                chat.sendInRoom(roomId, text)
            }.getOrNull()
            onResult(sent != null && sent.status != dev.trainchat.chat.MessageStatus.Failed)
        }
    }

    fun setAppVisible(visible: Boolean) {
        if (initialized) notifications.setAppVisible(visible)
        // Фоновой паузой владеет BackgroundPauseController (ProcessLifecycleOwner):
        // onPause Activity срабатывает и на диалоги, поэтому здесь флаг не трогаем.
        // B: при уходе в фон не ждём 3-секундного debounce — сбрасываем
        // историю на диск, иначе последние сообщения теряются при kill.
        if (!visible && initialized) {
            PlaybackController.saveProgress()
            chat.requestFlush()
        }
    }

    /** Есть сохранённая комната, к которой можно вернуться после перезапуска. */
    private fun requestedChatRoom(): String? = if (::connection.isInitialized) {
        connection.lastPayload.value?.let { runCatching { RoomId.of(it) }.getOrNull() }
    } else {
        null
    }

    /** Full PSK-derived binding for signed messages/commands (not the 4-byte UI room id). */
    private fun requestedSigningRoom(): String = if (::connection.isInitialized) {
        connection.lastPayload.value?.let { payload ->
            runCatching { RoomId.signingIdOfPsk(payload.psk()) }.getOrNull()
        }.orEmpty()
    } else {
        ""
    }

    fun retryChatHistory() {
        scope.launch {
            when (chat.historyIssue.value) {
                HistoryIssue.Read -> chat.activateRoom()
                HistoryIssue.Save -> chat.flushNow()
                HistoryIssue.Clear -> {
                    chat.retryClear()
                    requestedChatRoom()?.let { chat.switchRoom(it) }
                }
                HistoryIssue.Switch -> requestedChatRoom()?.let { chat.switchRoom(it) }
                null -> Unit
            }
        }
    }

    fun hasSavedSession(): Boolean {
        if (!initialized) return false
        return isSavedSessionUsable(
            saved = RoomHistoryRepository.lastSession.value,
            now = System.currentTimeMillis(),
        )
    }

    /**
     * Пытается вернуться в последнюю комнату.
     * @return true — восстановлена роль ведущего, false — гостя или нечего восстанавливать.
     */
    fun restoreLastSession(): Boolean {
        if (!hasSavedSession()) return false
        val saved = RoomHistoryRepository.lastSession.value ?: return false
        val payload = runCatching { PairingPayload.decode(saved.payload) }.getOrNull()
            ?: return false
        val isHost = saved.role == "host"
        if (isHost) {
            connection.startHosting(restore = payload)
        } else {
            connection.join(payload)
        }
        return isHost
    }
}

/** A notification disconnect action is valid only for the exact live session instance. */
internal fun isCurrentNotificationSession(
    actionSessionId: String?,
    currentSessionId: String?,
    inactive: Boolean,
): Boolean = !actionSessionId.isNullOrBlank() && actionSessionId == currentSessionId && !inactive

internal suspend fun savePlaybackProgressWhileActive(playing: StateFlow<Boolean>, save: () -> Unit) {
    playing.collectLatest { active ->
        if (!active) return@collectLatest
        try {
            while (true) {
                delay(10_000L)
                save()
            }
        } finally {
            if (!playing.value) save()
        }
    }
}

/** Shared process instance. */
val appGraph = AppGraph()
