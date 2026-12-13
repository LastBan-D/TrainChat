package dev.trainchat.di

import android.content.Context
import android.os.Build
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.ChatSessionBoundary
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
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.service.ChatSyncService
import dev.trainchat.sync.SyncEngine
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Ручная сборка зависимостей — пока без Hilt.
 *
 * Здесь живут: репозиторий чата, сменный транспорт, менеджер соединения
 * и координатор уведомлений. Всё создаётся один раз при старте приложения.
 */
object AppGraph {

    private var initialized = false

    val isInitialized: Boolean get() = initialized

    private val _openChatEvents = MutableStateFlow(0)
    val openChatEvents: StateFlow<Int> = _openChatEvents.asStateFlow()

    private lateinit var scope: CoroutineScope
    private lateinit var notifications: ChatNotificationCoordinator
    private lateinit var appContext: Context
    private var serviceStarted = false

    /**
     * Начало текущей сессии связи (локальные часы). Нужно, чтобы после
     * переподключения досылать только сообщения этой сессии, а «хвосты»
     * прошлых комнат не уходили новому собеседнику.
     */
    private var sessionStartedAtMillis = 0L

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

    fun init(context: Context) {
        if (initialized) return
        initialized = true

        val appContext = context.applicationContext
        this.appContext = appContext
        SettingsStore.init(appContext)
        MediaLibraryStore.init(appContext)
        // Keystore + файл истории комнат читаются в IO-акторе, не на Main.
        RoomHistoryRepository.initAsync(appContext)
        // Одна упавшая корутина не должна молча уносить приложение:
        // пишем причину в диагностику, остальные задачи продолжают работу.
        val crashHandler = CoroutineExceptionHandler { _, error ->
            DiagnosticsLog.add(
                "необработанная ошибка корутины: ${error.message ?: error::class.simpleName}",
            )
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashHandler)
        movieSelection = MovieSelectionCoordinator(appContext, scope, pickerProbeTokens, shaProbes)
        val deviceName = Build.MODEL ?: "Android"
        // Стабильный id установки: без него после перезапуска собеседник
        // считал бы устройство новым и отвергал правки старых сообщений.
        val deviceId = SettingsStore.installDeviceId()

        movieSelection.restoreLastMovie()

        transport = SwitchableTransport(scope)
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
        )
        chat.start()

        connection = ConnectionManager(
            context = appContext,
            scope = scope,
            deviceName = deviceName,
            localDeviceId = deviceId,
            identity = identity,
            transport = transport,
            localMedia = { MovieLibrary.info.value },
            requireApproval = true,
        )

        // История чата привязана к комнате: как только появляется QR
        // (хост) или гость входит по нему, комната становится текущей,
        // и чужая история из прошлого раза не показывается.
        scope.launch {
            connection.lastPayload.collect { payload ->
                val roomId = payload?.let { runCatching { RoomId.of(it) }.getOrNull() }
                if (roomId != null) chat.switchRoom(roomId)
            }
        }

        sync = SyncEngine(
            transport = transport,
            scope = scope,
            isHost = { connection.isHost },
            audioOffsetMs = { SettingsStore.audioOffsetMs },
            powerSaving = { SettingsStore.powerSaving },
            playbackActiveProvider = { playbackIntent(PlaybackController.peek()) },
        )
        // Позднее подключение: пока не пришёл первый Pong, смещение часов
        // неизвестно и якорь идущего хоста не превращается в позицию. Сразу
        // пересчитываем после первого Pong, не дожидаясь следующего якоря —
        // иначе при экономии энергии гость до 8 с играет с начала. Держим
        // это на уровне приложения, а не в экране плеера: воспроизведение
        // могли запустить из шторки или другого экрана.
        scope.launch {
            sync.pongCount.collect {
                PlaybackController.peek()?.let { player ->
                    if (player.currentMediaItem != null) applyRemoteState(player)
                }
            }
        }
        startSyncLoop()

        // Команды гостя: хост применяет у себя и сразу шлёт авторитетный якорь.
        scope.launch {
            sync.commands.collect { command ->
                val player = PlaybackController.peek() ?: return@collect
                RemoteControlGuard.markRemoteChange(command.positionMs)

                try {
                    when (command.action) {
                        PlaybackAction.PLAY -> player.play()
                        PlaybackAction.PAUSE -> player.pause()
                        PlaybackAction.SEEK -> player.seekTo(command.positionMs)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    DiagnosticsLog.add(
                        "хост: команда ${command.action} не применена: ${error.message}",
                    )
                }

                if (command.action == PlaybackAction.SEEK) {
                    DiagnosticsLog.add("хост: команда SEEK → ${command.positionMs} мс")
                }

                bestEffort {
                    sync.publish(
                        positionMs = when (command.action) {
                            // seekTo асинхронно: currentPosition может быть ещё старым.
                            PlaybackAction.SEEK -> command.positionMs
                            else -> player.currentPosition
                        },
                        playing = playbackIntent(player),
                    )
                }
            }
        }

        notifications = ChatNotificationCoordinator(
            context = appContext,
            repository = chat,
            scope = scope,
            peerName = { connection.peer.value?.name },
        )
        notifications.start()

        // Смена фильма должна сразу обновлять данные у собеседника: иначе
        // предупреждение «Файлы отличаются» остаётся от старого выбора.
        scope.launch {
            MovieLibrary.info.collect { info ->
                if (connection.status.value == ConnectionStatus.Connected) {
                    bestEffort { transport.send(MediaUpdate(media = info)) }
                }
            }
        }

        scope.launch {
            connection.status.collect { status ->
                // Граница чат-сессии: Idle/RoomClosed/Failed и «комната без
                // собеседника» начинают новую; Connected её не сдвигает,
                // чтобы сообщения, набранные во время подключения, досылались.
                sessionStartedAtMillis = ChatSessionBoundary.next(
                    current = sessionStartedAtMillis,
                    status = status,
                    now = System.currentTimeMillis(),
                )
                when (status) {
                    ConnectionStatus.Idle,
                    ConnectionStatus.RoomClosed,
                    ConnectionStatus.Failed,
                    -> {
                        stopService()
                        sync.stop()
                    }

                    ConnectionStatus.Connected -> {
                        // История комнаты читается только после установки связи:
                        // чужой QR или неудачный join не должны её затирать.
                        chat.activateRoom()
                        startService(connection.peer.value?.name)
                        sync.start()
                        connection.lastPayload.value?.takeIf { !it.hasWifi }?.let { payload ->
                            RoomHistoryRepository.rememberAsync(
                                payload = payload,
                                peerName = connection.peer.value?.name,
                                wasHost = connection.isHost,
                            )
                        }
                        // Всё, что не ушло во время обрыва, досылаем после reconnect.
                        // Границу захватываем в val: поле может смениться
                        // следующей эмиссией статуса раньше старта корутины.
                        val since = sessionStartedAtMillis
                        scope.launch { chat.retryFailed(sinceMillis = since) }
                    }

                    ConnectionStatus.StartingHotspot,
                    ConnectionStatus.Hosting,
                    ConnectionStatus.Searching,
                    ConnectionStatus.Connecting,
                    ConnectionStatus.Handshaking,
                    ConnectionStatus.WaitingApproval,
                    ConnectionStatus.Reconnecting,
                    -> {
                        // Сервис поднимаем с момента создания комнаты, пока приложение
                        // на переднем плане: из фона Android не даст это сделать.
                        startService(null)
                        sync.stop()
                    }
                }
            }
        }
    }

    private fun startService(peerName: String?) {
        // На Android 12+ запуск FGS из фона может быть запрещён системой.
        // Это не должно убивать подписку на статусы и синхронизацию.
        runCatching {
            if (!serviceStarted) {
                ChatSyncService.start(appContext, peerName)
                serviceStarted = true
            } else if (peerName != null) {
                ChatSyncService.start(appContext, peerName)
            }
        }.onFailure {
            DiagnosticsLog.add("сервис: запуск отклонён системой: ${it.message}")
        }
    }

    private fun stopService() {
        if (serviceStarted) {
            runCatching { ChatSyncService.stop(appContext) }
            serviceStarted = false
        }
    }

    /**
     * Единая точка применения якоря гостем: вызывается и из плеера (сразу
     * при получении якоря), и из фонового цикла. Обе ветки используют одну
     * логику, поэтому повторной/противоречивой перемотки не возникает.
     */
    suspend fun applyRemoteState(player: ExoPlayer) {
        if (connection.isHost || sync.backgroundPaused || !sync.anchorIsFresh()) return
        val anchor = sync.remoteAnchor.value ?: return

        bestEffort {
            // При буферизации состояние кадров не отражает намерение играть.
            // Пауза хоста должна действовать до завершения буферизации у гостя.
            if (anchor.playing != player.playWhenReady) {
                RemoteControlGuard.markRemoteChange(player.currentPosition)
                player.playWhenReady = anchor.playing
            }

            when (val correction = sync.correctionFor(player.currentPosition)) {
                null -> {
                    // Скорость возвращаем только когда ошибки действительно нет.
                    // Иначе «null» означает «нет свежего якоря/смещения», и
                    // сброс скорости ломал начатую коррекцию.
                    val error = sync.errorMsFor(player.currentPosition)
                    if (error != null &&
                        kotlin.math.abs(error) < SPEED_RESET_DEAD_ZONE_MS &&
                        player.playbackParameters.speed != 1f
                    ) {
                        player.setPlaybackSpeed(1f)
                    }
                }

                else -> correction.seekToMs?.let { target ->
                    // Якорь, из которого посчитан target, уже отыгран —
                    // пока не придёт следующий, повторно не корректируем.
                    val duration = player.duration
                    val safeTarget = if (duration > 0) target.coerceIn(0L, duration) else target
                    sync.noteLocalChange()
                    RemoteControlGuard.markRemoteChange(safeTarget)
                    DiagnosticsLog.add("гость: подгонка позиции → $safeTarget мс")
                    player.seekTo(safeTarget)
                } ?: correction.speed?.let { speed ->
                    // Скорость не порождает событий play/pause/seek — эха не будет.
                    player.setPlaybackSpeed(speed.toFloat())
                }
            }
        }
    }

    /**
     * Намерение играть, а не «кадры прямо сейчас идут»: при буферизации
     * `isPlaying == false`, хотя пользователь паузу не нажимал.
     */
    private fun playbackIntent(player: ExoPlayer?): Boolean = player != null &&
        player.currentMediaItem != null &&
        player.playWhenReady &&
        player.playbackState != Player.STATE_ENDED

    /**
     * Периодическая синхронизация на уровне приложения: продолжает работать,
     * когда хост или гость ушли из плеера в чат.
     */
    private fun startSyncLoop() {
        scope.launch {
            while (true) {
                // Пока комнаты нет — вообще не просыпаемся.
                connection.status.first { it == ConnectionStatus.Connected }

                while (connection.status.value == ConnectionStatus.Connected) {
                    val player = PlaybackController.peek()
                    sync.setPlaybackActive(playbackIntent(player))

                    if (player == null || player.currentMediaItem == null) {
                        // Без фильма синхронизировать нечего; не будим устройство
                        // каждые 2 с — плеер сам сообщит, когда начнёт играть.
                        delay(10_000L)
                        continue
                    }

                    if (connection.isHost) {
                        bestEffort {
                            sync.publish(
                                positionMs = player.currentPosition,
                                playing = playbackIntent(player),
                            )
                        }
                    } else {
                        applyRemoteState(player)
                    }

                    val saving = SettingsStore.powerSaving
                    delay(
                        when {
                            player.isPlaying && saving -> 8_000L
                            player.isPlaying -> 1_000L
                            // На паузе состояние почти не меняется — можно реже.
                            saving -> 30_000L
                            else -> 5_000L
                        },
                    )
                }
            }
        }
    }

    /** Запрос «открыть чат» из уведомления. */
    fun requestOpenChat() {
        if (!initialized) return
        _openChatEvents.value += 1
    }

    /** Досчитать SHA-256 выбранного фильма (см. [MovieSelectionCoordinator]). */
    fun ensureMovieSha(uri: android.net.Uri) {
        if (!initialized) return
        movieSelection.ensureMovieSha(uri)
    }

    /** Выбор фильма через системный picker (см. [MovieSelectionCoordinator]). */
    fun selectPickedMovie(uri: android.net.Uri) {
        if (!initialized) return
        movieSelection.selectPickedMovie(uri)
    }

    /**
     * Отключение по кнопке в постоянном уведомлении. closeRoom отправляет
     * собеседнику Bye, поэтому сессия завершается у обеих сторон.
     */
    fun disconnectFromNotification() {
        if (!initialized) return
        DiagnosticsLog.add("уведомление: отключение из шторки")
        connection.closeRoom()
    }

    /** Быстрый ответ из уведомления. */
    fun sendFromNotification(text: String, onResult: (Boolean) -> Unit = {}) {
        if (!initialized) {
            onResult(false)
            return
        }
        scope.launch {
            // goAsync() у получателя живёт 10 секунд — не держим дольше.
            // Отправку не отменяем: отмена посреди записи кадра могла бы
            // сдвинуть счётчик шифрования и порвать канал. Ждём только
            // результат, а сама отправка доживает в фоне.
            val sending = scope.async { chat.send(text) }
            val sent = kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                runCatching { sending.await() }.getOrNull()
            }
            onResult(sent != null && sent.status != dev.trainchat.chat.MessageStatus.Failed)
        }
    }

    fun setAppVisible(visible: Boolean) {
        if (initialized) notifications.setAppVisible(visible)
        // Возврат в приложение — единственная надёжная точка снятия фоновой
        // паузы: экран плеера мог быть уничтожен в фоне и не прислать ON_START.
        if (visible) sync.backgroundPaused = false
        // B: при уходе в фон не ждём 3-секундного debounce — сбрасываем
        // историю на диск, иначе последние сообщения теряются при kill.
        if (!visible && initialized) chat.requestFlush()
    }

    /** Есть сохранённая комната, к которой можно вернуться после перезапуска. */
    private fun requestedChatRoom(): String? = if (::connection.isInitialized) {
        connection.lastPayload.value?.let { runCatching { RoomId.of(it) }.getOrNull() }
    } else {
        null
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
        val saved = RoomHistoryRepository.lastSession.value ?: return false
        return saved.savedAt > 0 &&
            System.currentTimeMillis() - saved.savedAt < 24 * 60 * 60 * 1000L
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
            connection.startHosting(createHotspot = payload.hasWifi, restore = payload)
        } else {
            connection.join(payload)
        }
        return isHost
    }

    private const val SPEED_RESET_DEAD_ZONE_MS = 40L
}
