package dev.trainchat.media

import androidx.annotation.OptIn
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ForwardingTimeline

/** SystemUI reads the session independently of the notification visibility flag. */
@OptIn(UnstableApi::class)
internal class PrivateSessionPlayer(player: Player, label: String) : ForwardingSimpleBasePlayer(player) {
    private val publicMetadata = MediaMetadata.Builder().setTitle(label).build()
    private val publicItem = MediaItem.Builder().setMediaMetadata(publicMetadata).build()

    override fun getState(): State {
        val state = super.getState()
        val timeline = object : ForwardingTimeline(state.timeline) {
            override fun getWindow(index: Int, window: Timeline.Window, projectionUs: Long): Timeline.Window {
                super.getWindow(index, window, projectionUs)
                window.mediaItem = publicItem
                return window
            }
        }
        return state.buildUpon()
            .setPlaylist(timeline, state.currentTracks, publicMetadata)
            .setPlaylistMetadata(MediaMetadata.EMPTY)
            .build()
    }
}
