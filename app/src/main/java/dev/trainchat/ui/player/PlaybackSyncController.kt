package dev.trainchat.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.playbackIntent
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.mediaSyncAllowed
import dev.trainchat.sync.SyncEngine
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/**
 * App-lifetime player events for room synchronization. Bound to the active [ExoPlayer]
 * regardless of which screen is visible, so SystemUI controls work from Chat or Library too.
 */
@OptIn(UnstableApi::class)
internal suspend fun bindPlaybackSyncEvents(
    player: ExoPlayer,
    scope: CoroutineScope,
    connection: ConnectionManager,
    sync: SyncEngine,
) {
    fun isActivePlayer(): Boolean = player === PlaybackController.peek() && !player.isReleased

    fun isPrepared(): Boolean = PlaybackController.isPreparedFor(
        player,
        MovieSelectionStore.uri.value?.toString(),
        MovieSelectionStore.contentGeneration.value,
    )

    val mediaAllowed = {
        isPrepared() && mediaSyncAllowed(MovieSelectionStore.info.value, connection.peer.value?.media)
    }

    val localPauseDispatcher = GuestLocalPauseDispatcher(
        scope = scope,
        send = { action, positionMs -> sync.sendCommand(action, positionMs) },
        noteLocalChange = sync::noteLocalChange,
        holdLocalPause = sync::holdLocalPause,
    )

    fun publishState(positionMs: Long, playing: Boolean) {
        scope.launch {
            if (!connection.isHost) return@launch
            if (!isActivePlayer()) return@launch
            if (!isPrepared()) return@launch
            if (connection.status.value != ConnectionStatus.Connected) return@launch
            bestEffort { sync.publish(positionMs, playing) }
        }
    }

    fun publishImmediately(positionMs: Long) {
        publishState(positionMs, playbackIntent(player))
    }

    val listener = object : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            if (!isActivePlayer()) return
            sync.setPlaybackActive(playbackIntent(player))
            if (playing && connection.isHost) {
                publishImmediately(player.currentPosition)
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!isActivePlayer()) return
            val audioInterruptionPause = !playWhenReady &&
                (
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                        reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
                    )
            val localCommand = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE ||
                audioInterruptionPause
            if (connection.isHost) {
                publishImmediately(player.currentPosition)
            } else if (
                localCommand &&
                (
                    audioInterruptionPause ||
                        !RemoteControlGuard.shouldSuppress(
                            player.currentPosition,
                            kind = RemoteControlGuard.Kind.PLAY_STATE,
                        )
                    )
            ) {
                // Explicit play from the notification/shade in the background lifts the
                // background pause; otherwise the guest command disappears before UI return.
                if (playWhenReady && sync.backgroundPaused) sync.backgroundPaused = false
                if (playWhenReady) sync.clearLocalPauseHold()
                if (!sync.backgroundPaused || audioInterruptionPause) {
                    localPauseDispatcher.dispatch(
                        playWhenReady = playWhenReady,
                        audioInterruptionPause = audioInterruptionPause,
                        mediaAllowed = mediaAllowed(),
                        positionMs = { player.currentPosition },
                    )
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!isActivePlayer()) return
            if (playbackState == Player.STATE_ENDED) {
                val endPolicy = playbackEndPolicy(
                    isConnected = connection.status.value == ConnectionStatus.Connected,
                    isHost = connection.isHost,
                )
                if (endPolicy.restartLocalPlayer) {
                    player.seekTo(0)
                    player.play()
                    if (endPolicy.publishHostRestart) publishState(0, true)
                }
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            if (!isActivePlayer()) return
            if (reason != SEEK_DISCONTINUITY) return
            when (playbackSeekRoute(connection.isHost)) {
                PlaybackSeekRoute.HostAnchor -> {
                    DiagnosticsLog.add("хост: перемотка → ${newPosition.positionMs} мс")
                    publishImmediately(newPosition.positionMs)
                }

                PlaybackSeekRoute.GuestCommand -> if (!RemoteControlGuard.shouldSuppress(
                        newPosition.positionMs,
                        kind = RemoteControlGuard.Kind.SEEK,
                    ) &&
                    mediaAllowed()
                ) {
                    sync.noteLocalChange()
                    DiagnosticsLog.add("гость: перемотка → ${newPosition.positionMs} мс")
                    scope.launch {
                        bestEffort {
                            sync.sendCommand(PlaybackAction.SEEK, newPosition.positionMs)
                        }
                    }
                }
            }
        }
    }
    player.addListener(listener)
    if (isActivePlayer()) sync.setPlaybackActive(playbackIntent(player))
    try {
        awaitCancellation()
    } finally {
        player.removeListener(listener)
    }
}

private const val SEEK_DISCONTINUITY = 1

/**
 * Sends local guest PLAY/PAUSE commands and arms the local audio-pause hold only
 * after the command was actually dispatched successfully; a rejected media
 * context or failed send must not leave the player permanently held.
 */
internal class GuestLocalPauseDispatcher(
    private val scope: CoroutineScope,
    private val send: suspend (PlaybackAction, Long) -> Unit,
    private val noteLocalChange: () -> Unit,
    private val holdLocalPause: () -> Unit,
) {
    fun dispatch(
        playWhenReady: Boolean,
        audioInterruptionPause: Boolean,
        mediaAllowed: Boolean,
        positionMs: () -> Long,
    ) {
        if (!mediaAllowed) return
        noteLocalChange()
        scope.launch {
            var sent = false
            try {
                send(
                    if (playWhenReady) PlaybackAction.PLAY else PlaybackAction.PAUSE,
                    positionMs(),
                )
                sent = true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // best-effort delivery; without a sent PAUSE there is no hold.
            }
            if (sent && audioInterruptionPause) holdLocalPause()
        }
    }
}
