package dev.trainchat.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import dev.trainchat.R

/** Каналы уведомлений. Создаются один раз при старте приложения. */
object NotificationChannels {

    const val MESSAGES = "messages"
    const val SERVICE = "service"
    const val PLAYBACK = "playback"

    fun create(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val messages = NotificationChannel(
            MESSAGES,
            context.getString(R.string.notification_channel_messages_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.notification_channel_messages_desc)
            // Канал задаёт потолок видимости: PUBLIC на канале разрешил бы
            // текст на локскрине вопреки замыслу ChatNotifier (PRIVATE).
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        val service = NotificationChannel(
            SERVICE,
            context.getString(R.string.notification_channel_service_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_service_desc)
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        val playback = NotificationChannel(
            PLAYBACK,
            context.getString(R.string.notification_channel_playback_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.notification_channel_playback_desc)
            setShowBadge(false)
            lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
        }

        manager.createNotificationChannels(listOf(messages, service, playback))
    }
}
