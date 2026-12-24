package dev.trainchat.ui

import android.os.Looper
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import java.lang.reflect.Proxy

/**
 * Lightweight ExoPlayer proxy for Robolectric Compose tests.
 *
 * A real ExoPlayer.release() can hang under the paused Compose/Robolectric
 * looper on hosted CI, so screens that only read player state get this proxy.
 */
internal fun coverageFakeExoPlayer(): ExoPlayer =
    Proxy.newProxyInstance(
        ExoPlayer::class.java.classLoader,
        arrayOf(ExoPlayer::class.java),
    ) { instance, method, args ->
        when (method.name) {
            "getApplicationLooper" -> Looper.getMainLooper()
            "getPlaybackState" -> Player.STATE_IDLE
            "getPlaybackSuppressionReason" -> Player.PLAYBACK_SUPPRESSION_REASON_NONE
            "getPlaybackParameters" -> PlaybackParameters.DEFAULT
            "getCurrentTracks" -> Tracks.EMPTY
            "getMediaMetadata" -> MediaMetadata.EMPTY
            "getVideoSize" -> VideoSize.UNKNOWN
            "getDeviceInfo" -> DeviceInfo.UNKNOWN
            "getAvailableCommands" -> Player.Commands.EMPTY
            "getPlayerError" -> null
            "getVolume" -> 1f
            "isReleased" -> false
            "isPlaying", "isLoading", "getShuffleModeEnabled", "isPlayingAd" -> false
            "getDuration", "getCurrentPosition", "getBufferedPosition",
            "getContentPosition", "getTotalBufferedDuration",
            -> 0L
            "toString" -> "CoverageFakeExoPlayer"
            "hashCode" -> System.identityHashCode(instance)
            "equals" -> instance === args?.firstOrNull()
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                Float::class.javaPrimitiveType -> 0f
                Double::class.javaPrimitiveType -> 0.0
                else -> null
            }
        }
    } as ExoPlayer
