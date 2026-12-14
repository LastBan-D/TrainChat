package dev.trainchat.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.AppGraph
import dev.trainchat.di.playbackIntent
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.launch

@Composable
@Suppress("FunctionNaming")
internal fun PlaybackSyncBridge(player: ExoPlayer, playbackTicker: PlaybackTicker, onPlaybackError: () -> Unit) {
    val sync = AppGraph.sync
    val uiScope = rememberCoroutineScope()
    val handlePlaybackError by rememberUpdatedState(onPlaybackError)
    val publishState = fun(positionMs: Long, playing: Boolean) {
        uiScope.launch {
            if (AppGraph.connection.isHost &&
                AppGraph.connection.status.value == ConnectionStatus.Connected
            ) {
                bestEffort { sync.publish(positionMs, playing) }
            }
        }
    }

    val publishImmediately = fun(positionMs: Long) {
        publishState(positionMs, playbackIntent(player))
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                playbackTicker.isPlaying.value = playing
                sync.setPlaybackActive(playbackIntent(player))
                // Буферизация закончилась — сообщаем партнёру актуальное
                // состояние, иначе он останется на паузе из-за ложного якоря.
                if (playing && AppGraph.connection.isHost) {
                    publishImmediately(player.currentPosition)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                val localCommand = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
                if (AppGraph.connection.isHost) {
                    publishImmediately(player.currentPosition)
                } else if (localCommand && !RemoteControlGuard.shouldSuppress(player.currentPosition)) {
                    // Явный play из шторки/локскрина в фоне снимает фоновую паузу:
                    // иначе команда гостя была бы проглочена до возврата в UI.
                    if (playWhenReady && sync.backgroundPaused) sync.backgroundPaused = false
                    if (!sync.backgroundPaused) {
                        sync.noteLocalChange()
                        uiScope.launch {
                            bestEffort {
                                sync.sendCommand(
                                    action = if (playWhenReady) PlaybackAction.PLAY else PlaybackAction.PAUSE,
                                    positionMs = player.currentPosition,
                                )
                            }
                        }
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                // Конец фильма: сразу сообщаем паузу, чтобы гости не тянулись
                // за позицией, которая уже вышла за длительность.
                if (playbackState == Player.STATE_ENDED && AppGraph.connection.isHost) {
                    publishState(player.currentPosition, false)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason != SEEK_DISCONTINUITY) return
                if (AppGraph.connection.isHost) {
                    DiagnosticsLog.add("хост: перемотка → ${newPosition.positionMs} мс")
                    publishImmediately(newPosition.positionMs)
                } else if (!RemoteControlGuard.shouldSuppress(newPosition.positionMs)) {
                    sync.noteLocalChange()
                    DiagnosticsLog.add("гость: перемотка → ${newPosition.positionMs} мс")
                    uiScope.launch {
                        bestEffort {
                            sync.sendCommand(PlaybackAction.SEEK, newPosition.positionMs)
                        }
                    }
                }
            }
        }
        player.addListener(listener)
        playbackTicker.isPlaying.value = player.isPlaying
        playbackTicker.durationMs.value = player.duration.takeIf { it > 0 } ?: 0L
        sync.setPlaybackActive(playbackIntent(player))
        onDispose { player.removeListener(listener) }
    }
}

private const val SEEK_DISCONTINUITY = 1
