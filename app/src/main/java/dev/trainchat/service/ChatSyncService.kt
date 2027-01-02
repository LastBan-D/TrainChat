package dev.trainchat.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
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
            // Система подняла сервис после смерти процесса, но appGraph и
            // соединение не восстановлены: держать «Подключено» нельзя.
            stopSelf()
            return START_NOT_STICKY
        }
        val status = intent.getStringExtra(EXTRA_STATUS)
            ?.let { runCatching { ConnectionStatus.valueOf(it) }.getOrNull() }
            ?: ConnectionStatus.Idle
        val sessionId = intent.getStringExtra(SessionActionReceiver.EXTRA_SESSION_ID)
        val notification = buildNotification(status, sessionId)

        // Система может запретить foreground-старт (приложение ушло в фон
        // между startForegroundService и onStartCommand). Без try процесс
        // упал бы целиком, поэтому просто снимаем уведомление и сервис.
        startForegroundOrStop(
            start = {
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
            },
            stop = { error ->
                DiagnosticsLog.addFailure("сервис: foreground запрещён", error)
                stopSelf()
            },
        )
        // Соединение живёт только вместе с процессом: перезапуск «с нуля»
        // давал бы вечное уведомление без сети.
        return START_NOT_STICKY
    }

    private fun buildNotification(status: ConnectionStatus, sessionId: String?): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_CHAT, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Идентичность PendingIntent — action+data (extras не учитываются):
        // id сессии в data делает действие комнаты A отдельным от комнаты B,
        // иначе FLAG_UPDATE_CURRENT перезаписывал бы старое действие новым.
        val disconnect = PendingIntent.getBroadcast(
            this,
            1,
            Intent(this, SessionActionReceiver::class.java)
                .setAction(SessionActionReceiver.ACTION_DISCONNECT)
                .setData(
                    Uri.Builder()
                        .scheme("trainchat")
                        .authority("notification-disconnect")
                        .appendPath(sessionId?.takeIf { it.isNotBlank() } ?: "unknown")
                        .build(),
                )
                .putExtra(SessionActionReceiver.EXTRA_SESSION_ID, sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, NotificationChannels.SERVICE)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                when (status) {
                    ConnectionStatus.StartingBle -> getString(R.string.service_status_starting_ble)
                    ConnectionStatus.Hosting -> getString(R.string.service_status_hosting)
                    ConnectionStatus.Searching -> getString(R.string.service_status_searching)
                    ConnectionStatus.Connecting -> getString(R.string.service_status_connecting)
                    ConnectionStatus.Handshaking -> getString(R.string.service_status_handshaking)
                    ConnectionStatus.WaitingApproval -> getString(R.string.service_status_waiting_approval)
                    ConnectionStatus.Reconnecting -> getString(R.string.service_status_reconnecting)
                    ConnectionStatus.Connected -> getString(R.string.service_status_connected)
                    else -> getString(R.string.service_status_working)
                },
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(R.drawable.ic_disconnect, getString(R.string.service_action_disconnect), disconnect)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 2001
        const val EXTRA_STATUS = "connection_status"

        fun start(context: Context, status: ConnectionStatus, sessionId: String? = null) {
            val intent = Intent(context, ChatSyncService::class.java)
                .putExtra(EXTRA_STATUS, status.name)
                .putExtra(SessionActionReceiver.EXTRA_SESSION_ID, sessionId)
            // A failed radio probe can stop the service before onStartCommand runs.
            // Start from the visible app without a promotion deadline during that probe.
            // onStartCommand still promotes immediately. Active sessions retain the FGS launch.
            if (status == ConnectionStatus.StartingBle || status == ConnectionStatus.Searching) {
                context.startService(intent)
            } else {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ChatSyncService::class.java))
        }
    }
}

internal fun startForegroundOrStop(start: () -> Unit, stop: (Throwable) -> Unit): Boolean {
    val result = runCatching(start)
    result.exceptionOrNull()?.let(stop)
    return result.isSuccess
}
