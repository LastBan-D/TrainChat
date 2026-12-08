package dev.trainchat.di

import android.content.Context
import android.os.Build
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.chat.ChatRepository
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.service.ChatSyncService
import dev.trainchat.sync.SyncEngine
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
        RoomHistoryRepository.init(appContext)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val deviceName = Build.MODEL ?: "Android"
        val deviceId = java.util.UUID.randomUUID().toString()

        // Возвращаем выбранный фильм после перезапуска, но только если доступ
        // к файлу реально сохранился (не все файловые менеджеры дают persistable URI).
        SettingsStore.movieUri?.let { raw ->
            runCatching { android.net.Uri.parse(raw) }.getOrNull()?.let { uri ->
                scope.launch(Dispatchers.IO) {
                    val readable = runCatching {
                        appContext.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                    }.getOrDefault(false)

                    if (readable) {
                        val name = SettingsStore.movieName
                        MovieLibrary.select(uri = uri, name = name)
                        val info = MediaProbe.probe(appContext, uri, name)
                        MovieLibrary.setInfo(info)
                        MediaLibraryStore.upsertInfo(uri, name ?: "Фильм", info)
                    } else {
                        SettingsStore.movieUri = null
                    }
                }
            }
        }

        transport = SwitchableTransport(scope)
        transport.configureLocal(deviceId, deviceName)
        chat = ChatRepository(
            transport = transport,
            scope = scope,
            store = EncryptedMessageStore(appContext),
            localId = deviceId,
            localName = deviceName,
        )
        chat.start()

        connection = ConnectionManager(
            context = appContext,
            scope = scope,
            deviceName = deviceName,
            localDeviceId = deviceId,
            transport = transport,
            localMedia = { MovieLibrary.info.value },
            requireApproval = true,
        )

        sync = SyncEngine(
            transport = transport,
            scope = scope,
            isHost = { connection.isHost },
            audioOffsetMs = { SettingsStore.audioOffsetMs },
            powerSaving = { SettingsStore.powerSaving },
        )
        startSyncLoop()

        // Команды гостя: хост применяет у себя и сразу шлёт авторитетный якорь.
        scope.launch {
            sync.commands.collect { command ->
                val player = PlaybackController.peek() ?: return@collect
                RemoteControlGuard.markRemoteChange(command.positionMs)

                when (command.action) {
                    PlaybackAction.PLAY -> player.play()
                    PlaybackAction.PAUSE -> player.pause()
                    PlaybackAction.SEEK -> player.seekTo(command.positionMs)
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
                        playing = player.isPlaying,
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
                when (status) {
                    ConnectionStatus.Idle,
                    ConnectionStatus.RoomClosed,
                    -> {
                        stopService()
                        sync.stop()
                    }

                    ConnectionStatus.Connected -> {
                        startService(connection.peer.value?.name)
                        sync.start()
                        connection.lastPayload.value?.let { payload ->
                            RoomHistoryRepository.remember(
                                payload = payload,
                                peerName = connection.peer.value?.name,
                                wasHost = connection.isHost,
                            )
                        }
                        // Всё, что не ушло во время обрыва, досылаем после reconnect.
                        scope.launch { chat.retryFailed() }
                    }

                    else -> {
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
        if (!serviceStarted) {
            ChatSyncService.start(appContext, peerName)
            serviceStarted = true
        } else if (peerName != null) {
            ChatSyncService.start(appContext, peerName)
        }
    }

    private fun stopService() {
        if (serviceStarted) {
            ChatSyncService.stop(appContext)
            serviceStarted = false
        }
    }

    /**
     * Единая точка применения якоря гостем: вызывается и из плеера (сразу
     * при получении якоря), и из фонового цикла. Обе ветки используют одну
     * логику, поэтому повторной/противоречивой перемотки не возникает.
     */
    suspend fun applyRemoteState(player: ExoPlayer) {
        if (connection.isHost || !sync.anchorIsFresh()) return
        val anchor = sync.remoteAnchor.value ?: return

        bestEffort {
            if (anchor.playing && !player.isPlaying) {
                RemoteControlGuard.markRemoteChange(player.currentPosition)
                player.play()
            }
            if (!anchor.playing && player.isPlaying) {
                RemoteControlGuard.markRemoteChange(player.currentPosition)
                player.pause()
            }

            when (val correction = sync.correctionFor(player.currentPosition)) {
                null -> if (player.playbackParameters.speed != 1f) {
                    player.setPlaybackSpeed(1f)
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

                    if (player == null || player.currentMediaItem == null) {
                        delay(60_000L)
                        continue
                    }

                    if (connection.isHost) {
                        bestEffort {
                            sync.publish(
                                positionMs = player.currentPosition,
                                playing = player.isPlaying,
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

    /** Быстрый ответ из уведомления. */
    fun sendFromNotification(text: String) {
        if (!initialized) return
        scope.launch { chat.send(text) }
    }

    fun setAppVisible(visible: Boolean) {
        if (initialized) notifications.setAppVisible(visible)
    }

    /** Есть сохранённая комната, к которой можно вернуться после перезапуска. */
    fun hasSavedSession(): Boolean {
        if (!initialized) return false
        val savedAt = SettingsStore.savedSessionAt
        return SettingsStore.savedSessionPayload != null &&
            savedAt > 0 &&
            System.currentTimeMillis() - savedAt < 24 * 60 * 60 * 1000L
    }

    /**
     * Пытается вернуться в последнюю комнату.
     * @return true — восстановлена роль ведущего, false — гостя или нечего восстанавливать.
     */
    fun restoreLastSession(): Boolean {
        if (!hasSavedSession()) return false
        val payload = runCatching {
            PairingPayload.decode(SettingsStore.savedSessionPayload!!)
        }.getOrNull() ?: return false
        val isHost = SettingsStore.savedSessionRole == "host"
        if (isHost) {
            connection.startHosting(createHotspot = payload.hasWifi, restore = payload)
        } else {
            connection.join(payload)
        }
        return isHost
    }
}
