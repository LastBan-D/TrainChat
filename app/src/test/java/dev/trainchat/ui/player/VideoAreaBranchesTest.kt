package dev.trainchat.ui.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.ui.theme.TrainChatTheme
import java.lang.reflect.Proxy
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for VideoArea empty/error/mismatch/buffering/controls states. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class VideoAreaBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private val ticker = PlaybackTicker()
    private val player = fakeExoPlayer()

    @Before
    fun setUp() {
        ticker.positionMs.value = 0L
        ticker.durationMs.value = 0L
        ticker.isPlaying.value = false
        ticker.isBuffering.value = false
        ticker.syncErrorMs.value = null
    }

    /**
     * VideoArea only subscribes to the player and passes it to PlayerView.
     * A real ExoPlayer cannot be released under the paused Compose/Robolectric
     * looper (release() blocks waiting for its playback thread), so the UI
     * branch tests use a lightweight Player/ExoPlayer proxy instead.
     */
    private fun fakeExoPlayer(): ExoPlayer =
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
                "isPlaying", "isLoading", "getShuffleModeEnabled", "isPlayingAd" -> false
                "getDuration", "getCurrentPosition", "getBufferedPosition",
                "getContentPosition", "getTotalBufferedDuration",
                -> 0L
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

    private fun render(
        uri: Uri?,
        mismatchLabel: String? = null,
        playerError: String? = null,
        controlsVisible: Boolean = true,
        landscape: Boolean = false,
        onOpenLibrary: () -> Unit = {},
        onRetryError: () -> Unit = {},
        onTogglePlay: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                VideoArea(
                    player = player,
                    playerToken = 1L,
                    frameGeneration = 1L,
                    uri = uri,
                    mismatchLabel = mismatchLabel,
                    playerError = playerError,
                    ticker = ticker,
                    controlsVisible = controlsVisible,
                    onTap = {},
                    onTogglePlay = onTogglePlay,
                    onSeek = {},
                    onOpenLibrary = onOpenLibrary,
                    onRetryError = onRetryError,
                    landscape = landscape,
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `no movie shows chooser and library link`() {
        var opened = false
        render(uri = null, onOpenLibrary = { opened = true })
        compose.onNodeWithText(str(R.string.common_choose_movie)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_open_library)).performClick()
        assertTrue("library must open from empty video area", opened)
    }

    @Test
    fun `mismatch label and playback error show banners with retry and library actions`() {
        var retried = false
        var opened = false
        render(
            uri = Uri.parse("content://movie/1"),
            mismatchLabel = "Другой фильм",
            playerError = "Ошибка файла",
            onRetryError = { retried = true },
            onOpenLibrary = { opened = true },
        )
        compose.onNodeWithText("Другой фильм").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.player_error_title)).assertIsDisplayed()
        compose.onNodeWithText("Ошибка файла").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        compose.onNodeWithText(str(R.string.common_open_library)).performClick()
        assertTrue("retry must propagate", retried)
        assertTrue("library must propagate", opened)
    }

    @Test
    fun `buffering without error shows spinner and play control`() {
        ticker.isBuffering.value = true
        var toggled = false
        render(uri = Uri.parse("content://movie/1"), playerError = null, controlsVisible = true, onTogglePlay = { toggled = true })
        compose.onAllNodesWithText(str(R.string.player_error_title)).assertCountEquals(0)
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.player_cd_play)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.player_cd_play)).performClick()
        assertTrue("play control must propagate toggle", toggled)
    }

    @Test
    fun `hidden controls in landscape omit play button`() {
        render(uri = Uri.parse("content://movie/1"), playerError = null, controlsVisible = false, landscape = true)
        compose.onAllNodesWithContentDescription(str(R.string.player_cd_play)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.player_seek_back)).assertCountEquals(0)
    }
}
