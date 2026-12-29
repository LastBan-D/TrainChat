package dev.trainchat.di

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.connect.ConnectionStateView
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.playbackIntent
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.mediaSyncAllowed
import dev.trainchat.sync.SyncEngine
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * App-lifetime player events for room synchronization. Bound to the active [ExoPlayer]
 * regardless of which screen is visible, so SystemUI controls work from Chat or Library too.
 */
@OptIn(UnstableApi::class)
internal suspend fun bindPlaybackSyncEvents(
    player: ExoPlayer,
    connection: ConnectionStateView,
    sync: SyncEngine,
    hasCompatibleGuest: (MediaInfo?) -> Boolean,
    activePlayer: () -> ExoPlayer? = PlaybackController::peek,
    preparedFor: (ExoPlayer, String?, Long) -> Boolean = PlaybackController::isPreparedFor,
): Unit = coroutineScope {
    val scope = this
    fun isActivePlayer(): Boolean = player === activePlayer() && !player.isReleased

    fun isPrepared(): Boolean = preparedFor(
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
        clearLocalPause = sync::clearLocalPauseHold,
    )

    fun publishState(positionMs: Long, playing: Boolean) {
        scope.launch {
            if (!connection.isHost) return@launch
            if (!isActivePlayer()) return@launch
            if (!isPrepared()) return@launch
            if (connection.status.value != ConnectionStatus.Connected) return@launch
            if (!hasCompatibleGuest(MovieSelectionStore.info.value)) return@launch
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
            if (audioInterruptionPause) sync.holdAudioPause()
            if (playWhenReady && localCommand) sync.resumeAudio()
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
            if (reason != Player.DISCONTINUITY_REASON_SEEK) return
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
        sync.clearLocalPauseHold()
    }
}

/** Keeps a local pause in effect while the request is in flight and until the host confirms it. */
internal class GuestLocalPauseDispatcher(
    private val scope: CoroutineScope,
    private val send: suspend (PlaybackAction, Long) -> Boolean,
    private val noteLocalChange: () -> Unit,
    private val holdLocalPause: () -> Unit,
    private val clearLocalPause: () -> Unit,
) {
    private var commandGeneration = 0L

    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    fun dispatch(
        playWhenReady: Boolean,
        mediaAllowed: Boolean,
        positionMs: () -> Long,
    ) {
        if (!mediaAllowed) return
        val generation = ++commandGeneration
        noteLocalChange()
        if (!playWhenReady) holdLocalPause()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var sent = false
            try {
                ensureActive()
                sent = send(
                    if (playWhenReady) PlaybackAction.PLAY else PlaybackAction.PAUSE,
                    positionMs(),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Transport delivery is best effort.
            } finally {
                if (!sent && !playWhenReady && generation == commandGeneration) clearLocalPause()
            }
        }
    }
}
