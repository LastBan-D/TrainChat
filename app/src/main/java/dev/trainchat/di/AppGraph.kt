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
import kotlinx.coroutines.launch

/**
 * Ручная сборка зависимостей — пока без Hilt.
 *
 * Здесь живут: репозиторий чата, сменный транспорт, менеджер соединения
 * и координатор уведомлений. Всё создаётся один раз при старте приложения.
 */
object AppGraph {

    private var initialized = false

    private lateinit var scope: CoroutineScope
    private lateinit var notifications: ChatNotificationCoordinator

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
                    ConnectionStatus.Connected -> {
                        ChatSyncService.start(appContext)
                        sync.start()
                    }

                    ConnectionStatus.Idle,
                    ConnectionStatus.Failed,
                    -> {
                        ChatSyncService.stop(appContext)
                        sync.stop()
                    }

                    else -> Unit
                }
            }
        }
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
