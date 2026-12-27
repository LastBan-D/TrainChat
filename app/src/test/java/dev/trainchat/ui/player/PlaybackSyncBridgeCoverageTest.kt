package dev.trainchat.ui.player

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.ui.theme.TrainChatTheme
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Behavioral coverage for the PlayerScreen display bridge listener. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackSyncBridgeCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private class FakePlayer {
        val listeners = mutableListOf<Player.Listener>()
        var playing = false
        var playbackState = Player.STATE_IDLE
        var duration = 0L

        val proxy: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java),
        ) { instance, method, args ->
            when (method.name) {
                "addListener" -> {
                    listeners += args[0] as Player.Listener
                    null
                }

                "removeListener" -> {
                    listeners -= args[0] as Player.Listener
                    null
                }

                "isPlaying" -> playing
                "getPlaybackState" -> playbackState
                "getDuration" -> duration
                "toString" -> "FakeExoPlayer"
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

        fun listener(): Player.Listener = listeners.single()
    }

    @Test
    fun `bridge seeds ticker and forwards all player listener events`() {
        val player = FakePlayer().apply {
            playing = true
            playbackState = Player.STATE_BUFFERING
            duration = 60_000L
        }
        val ticker = PlaybackTicker()
        var errorCalls = 0
        compose.setContent {
            TrainChatTheme {
                PlaybackSyncBridge(player.proxy, ticker, onPlaybackError = { errorCalls += 1 })
            }
        }
        compose.waitForIdle()

        assertTrue(ticker.isPlaying.value)
        assertTrue(ticker.isBuffering.value)
        assertEquals(60_000L, ticker.durationMs.longValue)
        assertEquals(1, player.listeners.size)

        player.listener().onIsPlayingChanged(false)
        assertFalse(ticker.isPlaying.value)

        player.listener().onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(ticker.isBuffering.value)

        player.listener().onPlaybackStateChanged(Player.STATE_BUFFERING)
        assertTrue(ticker.isBuffering.value)

        player.listener().onPlayerError(
            PlaybackException("decoder", null, PlaybackException.ERROR_CODE_UNSPECIFIED),
        )
        assertEquals("player error must propagate to host callback", 1, errorCalls)
    }

    @Test
    fun `bridge treats unknown duration as zero and removes listener on dispose`() {
        val player = FakePlayer().apply { duration = C.TIME_UNSET }
        val ticker = PlaybackTicker()
        val show = mutableStateOf(true)
        compose.setContent {
            TrainChatTheme {
                if (show.value) {
                    PlaybackSyncBridge(player.proxy, ticker, onPlaybackError = {})
                }
            }
        }
        compose.waitForIdle()
        assertEquals(0L, ticker.durationMs.longValue)
        assertEquals(1, player.listeners.size)

        show.value = false
        compose.waitForIdle()
        assertTrue("dispose must detach the bridge listener", player.listeners.isEmpty())
    }
}
