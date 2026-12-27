package dev.trainchat.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Screen-only display state for the player. Network-facing synchronization lives in
 * [bindPlaybackSyncEvents] at app/session lifetime so it survives leaving Player or rotation.
 */
@Composable
@Suppress("FunctionNaming")
internal fun PlaybackSyncBridge(
    player: ExoPlayer,
    playbackTicker: PlaybackTicker,
    onPlaybackError: () -> Unit,
) {
    val handlePlaybackError by rememberUpdatedState(onPlaybackError)
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                playbackTicker.isPlaying.value = playing
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                playbackTicker.isBuffering.value = playbackState == Player.STATE_BUFFERING
            }
        }
        player.addListener(listener)
        playbackTicker.isPlaying.value = player.isPlaying
        playbackTicker.isBuffering.value = player.playbackState == Player.STATE_BUFFERING
        playbackTicker.durationMs.longValue = player.duration.takeIf { it > 0 } ?: 0L
        onDispose { player.removeListener(listener) }
    }
}
