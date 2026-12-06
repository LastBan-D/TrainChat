package dev.trainchat.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.notify.NotificationChannels

/**
 * Foreground-сервис, который держит процесс живым, пока есть соединение.
 *
 * Без него Android может убить приложение в фоне, и сообщения перестанут
 * приходить. Постоянное уведомление — цена надёжности, согласовано.
 */
class ChatSyncService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, NotificationChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("TrainChat")
            .setContentText("Подключено к собеседнику")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 2001

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ChatSyncService::class.java),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ChatSyncService::class.java))
        }
    }
}
