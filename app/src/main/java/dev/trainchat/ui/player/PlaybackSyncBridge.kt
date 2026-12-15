package dev.trainchat.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.playbackIntent
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.sync.SyncEngine
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.launch

@Composable
@Suppress("FunctionNaming")
internal fun PlaybackSyncBridge(
    player: ExoPlayer,
    playbackTicker: PlaybackTicker,
    connection: ConnectionManager,
    sync: SyncEngine,
    onPlaybackError: () -> Unit,
) {
    val uiScope = rememberCoroutineScope()
    val handlePlaybackError by rememberUpdatedState(onPlaybackError)
    val publishState = fun(positionMs: Long, playing: Boolean) {
        uiScope.launch {
            if (connection.isHost &&
                connection.status.value == ConnectionStatus.Connected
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
                if (playing && connection.isHost) {
                    publishImmediately(player.currentPosition)
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                val localCommand = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                    reason == Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
                if (connection.isHost) {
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
                playbackTicker.isBuffering.value = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_ENDED) {
                    // Хост комнаты управляет концом фильма; гость ждёт его
                    // синхронизацию, чтобы не уйти вперёд самостоятельно.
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
                if (reason != SEEK_DISCONTINUITY) return
                when (playbackSeekRoute(connection.isHost)) {
                    PlaybackSeekRoute.HostAnchor -> {
                        DiagnosticsLog.add("хост: перемотка → ${newPosition.positionMs} мс")
                        publishImmediately(newPosition.positionMs)
                    }

                    PlaybackSeekRoute.GuestCommand -> if (!RemoteControlGuard.shouldSuppress(newPosition.positionMs)) {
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
        }
        player.addListener(listener)
        playbackTicker.isPlaying.value = player.isPlaying
        playbackTicker.isBuffering.value = player.playbackState == Player.STATE_BUFFERING
        playbackTicker.durationMs.value = player.duration.takeIf { it > 0 } ?: 0L
        sync.setPlaybackActive(playbackIntent(player))
        onDispose { player.removeListener(listener) }
    }
}

private const val SEEK_DISCONTINUITY = 1
