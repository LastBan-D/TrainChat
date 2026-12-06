package dev.trainchat.di

import android.content.Context
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.ChatTransport
import dev.trainchat.notify.ChatNotificationCoordinator
import dev.trainchat.proto.Message
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/**
 * Ручная сборка зависимостей — пока без Hilt.
 *
 * Транспорт здесь «офлайн»: приложение уже умеет хранить, показывать чат
 * и присылать уведомления, а реальная отправка появится вместе с экраном
 * спаривания и сервисом. Пока соединения нет, отправка честно завершается
 * статусом «не отправлено».
 */
object AppGraph {

    private var initialized = false

    private lateinit var scope: CoroutineScope
    private lateinit var notifications: ChatNotificationCoordinator

    lateinit var chat: ChatRepository
        private set

    fun init(context: Context) {
        if (initialized) return
        initialized = true

        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        chat = ChatRepository(transport = OfflineTransport, scope = scope)
        chat.start()

        notifications = ChatNotificationCoordinator(
            context = context.applicationContext,
            repository = chat,
            scope = scope,
        )
        notifications.start()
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

private object OfflineTransport : ChatTransport {
    override val incoming = emptyFlow<Message>()

    override suspend fun send(message: Message) {
        throw IllegalStateException("Нет подключения к собеседнику")
    }
}
