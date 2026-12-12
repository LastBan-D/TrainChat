package dev.trainchat.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/** Каналы уведомлений. Создаются один раз при старте приложения. */
object NotificationChannels {

    const val MESSAGES = "messages"
    const val SERVICE = "service"

    fun create(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val messages = NotificationChannel(
            MESSAGES,
            "Сообщения",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Новые сообщения от собеседника"
            // Канал задаёт потолок видимости: PUBLIC на канале разрешил бы
            // текст на локскрине вопреки замыслу ChatNotifier (PRIVATE).
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        val service = NotificationChannel(
            SERVICE,
            "Соединение",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Постоянное уведомление о подключении к собеседнику"
            setShowBadge(false)
        }

        manager.createNotificationChannels(listOf(messages, service))
    }
}
