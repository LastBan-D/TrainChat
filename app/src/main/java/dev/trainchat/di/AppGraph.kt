package dev.trainchat.di

import android.content.Context
import android.os.Build
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.SettingsStore
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.service.ChatSyncService
import dev.trainchat.sync.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
        )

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
