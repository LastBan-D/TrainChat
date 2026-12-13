@file:Suppress("FunctionNaming") // Верхний регистр для composable.

package dev.trainchat.ui.player

import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultMediaDescriptionAdapter
import androidx.media3.ui.PlayerNotificationManager
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.media.PlaybackController

@OptIn(UnstableApi::class)
@Composable
internal fun PlaybackNotification(player: ExoPlayer) {
    val context = LocalContext.current
    val playbackChannelName = stringResource(R.string.player_channel_name)
    val mediaSession = remember { PlaybackController.mediaSession(context) }
    val playbackNotification = remember(playbackChannelName) {
        val channelId = "playback"
        context.getSystemService(android.app.NotificationManager::class.java)
            ?.createNotificationChannel(
                android.app.NotificationChannel(
                    channelId,
                    playbackChannelName,
                    android.app.NotificationManager.IMPORTANCE_LOW,
                ),
            )
        val openIntent = android.app.PendingIntent.getActivity(
            context,
            2,
            android.content.Intent(context, MainActivity::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        PlayerNotificationManager.Builder(context, 3001, channelId)
            .setMediaDescriptionAdapter(DefaultMediaDescriptionAdapter(openIntent))
            .setSmallIconResourceId(R.drawable.ic_launcher_foreground)
            .build()
            .apply {
                setMediaSessionToken(mediaSession.platformToken)
                setUsePreviousAction(false)
                setUseNextAction(false)
                setUseStopAction(false)
            }
    }

    DisposableEffect(playbackNotification) {
        playbackNotification.setPlayer(player)
        onDispose { playbackNotification.setPlayer(null) }
    }
}
