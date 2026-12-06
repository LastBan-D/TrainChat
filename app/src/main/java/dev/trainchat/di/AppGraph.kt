package dev.trainchat.di

import android.content.Context
import android.os.Build
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.service.ChatSyncService
import dev.trainchat.sync.SyncEngine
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
    private var lastSentMovieHash: String? = null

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
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        // Возвращаем выбранный фильм после перезапуска, но только если доступ
        // к файлу реально сохранился (не все файловые менеджеры дают persistable URI).
        SettingsStore.movieUri?.let { raw ->
            runCatching { android.net.Uri.parse(raw) }.getOrNull()?.let { uri ->
                scope.launch(Dispatchers.IO) {
                    val readable = runCatching {
                        appContext.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                    }.getOrDefault(false)

                    if (readable) {
                        MovieLibrary.select(
                            uri = uri,
                            name = SettingsStore.movieName,
                            hash = SettingsStore.movieHash,
                        )
                    } else {
                        SettingsStore.movieUri = null
                        SettingsStore.movieHash = null
                    }
                }
            }
        }

        transport = SwitchableTransport(scope)
        chat = ChatRepository(
            transport = transport,
            scope = scope,
            store = EncryptedMessageStore(appContext),
        )
        chat.start()

        connection = ConnectionManager(
            context = appContext,
            scope = scope,
            deviceName = Build.MODEL ?: "Android",
            transport = transport,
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
                RemoteControlGuard.markRemoteChange()

                when (command.action) {
                    PlaybackAction.PLAY -> player.play()
                    PlaybackAction.PAUSE -> player.pause()
                    PlaybackAction.SEEK -> player.seekTo(command.positionMs)
                }

                bestEffort {
                    sync.publish(
                        positionMs = player.currentPosition,
                        playing = player.isPlaying,
                        fileHash = MovieLibrary.hash.value,
                    )
                }
            }
        }

        notifications = ChatNotificationCoordinator(
            context = appContext,
            repository = chat,
            scope = scope,
        )
        notifications.start()

        scope.launch {
            connection.status.collect { status ->
                when (status) {
                    ConnectionStatus.Idle -> {
                        stopService()
                        sync.stop()
                    }

                    ConnectionStatus.Connected -> {
                        lastSentMovieHash = null
                        startService(connection.peer.value?.name)
                        sync.start()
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

                    // Один раз на соединение сообщаем свой хеш фильма.
                    val localHash = MovieLibrary.hash.value
                    if (localHash != null && localHash != lastSentMovieHash) {
                        bestEffort { sync.sendMovieHash(localHash) }
                        lastSentMovieHash = localHash
                    }

                    if (player == null || player.currentMediaItem == null) {
                        delay(60_000L)
                        continue
                    }

                    if (connection.isHost) {
                        bestEffort {
                            sync.publish(
                                player.currentPosition,
                                player.isPlaying,
                                fileHash = MovieLibrary.hash.value,
                            )
                        }
                    } else {
                        bestEffort {
                            val anchorPlaying = sync.remoteAnchor.value?.playing
                            if (anchorPlaying == true && !player.isPlaying) player.play()
                            if (anchorPlaying == false && player.isPlaying) player.pause()

                            when (val correction = sync.correctionFor(player.currentPosition)) {
                                null -> if (player.playbackParameters.speed != 1f) {
                                    player.setPlaybackSpeed(1f)
                                }

                                else -> {
                                    RemoteControlGuard.markRemoteChange()
                                    correction.seekToMs?.let { player.seekTo(it) }
                                        ?: correction.speed?.let {
                                            player.setPlaybackSpeed(it.toFloat())
                                        }
                                }
                            }
                        }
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
}
