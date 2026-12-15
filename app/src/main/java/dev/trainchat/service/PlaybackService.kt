package dev.trainchat.service

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import dev.trainchat.R
import dev.trainchat.media.PlaybackController
import dev.trainchat.notify.NotificationChannels

/**
 * Foreground-сервис mediaPlayback: держит MediaSession и уведомление плеера
 * независимо от того, открыт ли PlayerScreen. Управление доступно из шторки
 * и с экрана блокировки (play/pause/stop); при явном stop или уничтожении
 * сервиса ExoPlayer и MediaSession освобождаются.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.create(this)
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId(NotificationChannels.PLAYBACK)
                .setChannelName(R.string.player_channel_name)
                .setNotificationId(NOTIFICATION_ID)
                .build(),
        )
        // MediaSessionService asks for a session when a controller binds, but
        // the system media controls need the session to exist as soon as the
        // player service starts. Without eagerly creating it, no session is
        // published to SystemUI while playback runs in the background.
        addSession(PlaybackController.mediaSession(this))
        PlaybackController.onStopRequested = { stopSelf() }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = PlaybackController.mediaSession(this)

    override fun onDestroy() {
        PlaybackController.onStopRequested = null
        PlaybackController.release()
        super.onDestroy()
    }

    companion object {
        const val NOTIFICATION_ID = 3001

        /** Запускает сервис из foreground-UI; повторный вызов безопасен. */
        fun start(context: Context) {
            runCatching {
                context.startService(Intent(context.applicationContext, PlaybackService::class.java))
            }
        }
    }
}
