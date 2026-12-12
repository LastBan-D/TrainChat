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
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.notify.NotificationChannels
import dev.trainchat.notify.SessionActionReceiver

/**
 * Foreground-сервис, который держит процесс живым, пока есть соединение.
 *
 * Без него Android может убить приложение в фоне, и сообщения перестанут
 * приходить. Постоянное уведомление — цена надёжности, согласовано.
 */
class ChatSyncService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Каналы нужны до первого уведомления, в том числе после перезапуска.
        NotificationChannels.create(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // Система подняла сервис после смерти процесса, но AppGraph и
            // соединение не восстановлены: держать «Подключено» нельзя.
            stopSelf()
            return START_NOT_STICKY
        }
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME)
        val notification = buildNotification(peerName)

        // Система может запретить foreground-старт (приложение ушло в фон
        // между startForegroundService и onStartCommand). Без try процесс
        // упал бы целиком, поэтому просто снимаем уведомление и сервис.
        val started = runCatching {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                // На Android 12–13 типа specialUse ещё нет.
                startForeground(NOTIFICATION_ID, notification)
            }
        }
        if (started.isFailure) {
            DiagnosticsLog.add("сервис: foreground запрещён: ${started.exceptionOrNull()?.message}")
            stopSelf()
        }
        // Соединение живёт только вместе с процессом: перезапуск «с нуля»
        // давал бы вечное уведомление без сети.
        return START_NOT_STICKY
    }

    private fun buildNotification(peerName: String?): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_CHAT, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val disconnect = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, SessionActionReceiver::class.java)
                .setAction(SessionActionReceiver.ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, NotificationChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("TrainChat")
            .setContentText(
                if (peerName.isNullOrBlank()) {
                    "Подключено к собеседнику"
                } else {
                    "Подключено к $peerName"
                },
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(R.drawable.ic_disconnect, "Отключиться", disconnect)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 2001
        const val EXTRA_PEER_NAME = "peer_name"

        fun start(context: Context, peerName: String? = null) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ChatSyncService::class.java)
                    .putExtra(EXTRA_PEER_NAME, peerName),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ChatSyncService::class.java))
        }
    }
}
