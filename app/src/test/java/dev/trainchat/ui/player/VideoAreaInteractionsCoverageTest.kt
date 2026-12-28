package dev.trainchat.ui.player

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Gesture, controls, first-frame marker and player release branch coverage for VideoArea. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class VideoAreaInteractionsCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private val ticker = PlaybackTicker()
    private val player = FakePlayer()
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int) = context.getString(id)

    @Before
    fun setUp() {
        ticker.positionMs.longValue = 0L
        ticker.durationMs.longValue = 0L
        ticker.isPlaying.value = false
        ticker.isBuffering.value = false
        ticker.syncErrorMs.value = null
    }

    private class FakePlayer {
        val listeners = mutableListOf<Player.Listener>()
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

        fun dispatchFirstFrame() {
            listeners.toList().forEach { it.onRenderedFirstFrame() }
        }
    }

    private fun render(
        uri: Uri?,
        controlsVisible: Boolean = true,
        landscape: Boolean = false,
        onTap: () -> Unit = {},
        onTogglePlay: () -> Unit = {},
        onSeek: (Long) -> Unit = {},
        onScrub: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                VideoArea(
                    player = player.proxy,
                    playerToken = 1L,
                    frameGeneration = 7L,
                    uri = uri,
                    mismatchLabel = null,
                    playerError = null,
                    ticker = ticker,
                    controlsVisible = controlsVisible,
                    onTap = onTap,
                    onTogglePlay = onTogglePlay,
                    onSeek = onSeek,
                    onScrub = onScrub,
                    onOpenLibrary = {},
                    onRetryError = {},
                    landscape = landscape,
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `video viewport keeps allocated bounds when controls change`() {
        val controlsVisible = mutableStateOf(true)
        compose.setContent {
            TrainChatTheme {
                Box(Modifier.width(320.dp).height(400.dp)) {
                    VideoArea(
                        player = player.proxy,
                        playerToken = 1L,
                        frameGeneration = 7L,
                        uri = null,
                        mismatchLabel = null,
                        playerError = null,
                        ticker = ticker,
                        controlsVisible = controlsVisible.value,
                        onTap = {},
                        onTogglePlay = {},
                        onSeek = {},
                        onOpenLibrary = {},
                        onRetryError = {},
                        landscape = false,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("trainchat_video_viewport").assertWidthIsEqualTo(320.dp).assertHeightIsEqualTo(400.dp)

        compose.runOnIdle { controlsVisible.value = false }
        compose.waitForIdle()
        compose.onNodeWithTag("trainchat_video_viewport").assertWidthIsEqualTo(320.dp).assertHeightIsEqualTo(400.dp)
    }

    @Test
    fun `single tap on video overlay invokes onTap`() {
        var taps = 0
        val seeks = mutableListOf<Long>()
        var scrubChanges = 0
        render(
            uri = Uri.parse("content://movie/1"),
            controlsVisible = false,
            onTap = { taps += 1 },
            onSeek = { seeks += it },
        )
        compose.onRoot().performTouchInput {
            click(Offset(width * 0.5f, width * 9f / 32f))
        }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertEquals(1, taps)
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun `double taps seek by side and clamp to duration boundaries`() {
        val seeks = mutableListOf<Long>()
        ticker.positionMs.longValue = 25_000L
        ticker.durationMs.longValue = 30_000L
        render(uri = Uri.parse("content://movie/1"), controlsVisible = false, onSeek = { seeks += it })

        compose.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.75f, width * 9f / 32f))
        }
        compose.waitForIdle()
        assertEquals(listOf(30_000L), seeks)

        ticker.positionMs.longValue = 5_000L
        compose.waitForIdle()
        compose.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.25f, width * 9f / 32f))
        }
        compose.waitForIdle()
        assertEquals(listOf(30_000L, 0L), seeks)

        ticker.positionMs.longValue = 1_000L
        ticker.durationMs.longValue = 0L
        compose.waitForIdle()
        compose.onRoot().performTouchInput {
            doubleClick(Offset(width * 0.75f, width * 9f / 32f))
        }
        compose.waitForIdle()
        assertEquals(listOf(30_000L, 0L, 11_000L), seeks)
    }

    @Test
    fun `controls expose pause back forward and slider actions`() {
        val seeks = mutableListOf<Long>()
        var toggles = 0
        var scrubChanges = 0
        ticker.positionMs.longValue = 25_000L
        ticker.durationMs.longValue = 60_000L
        ticker.isPlaying.value = true
        render(
            uri = Uri.parse("content://movie/1"),
            controlsVisible = true,
            onTogglePlay = { toggles += 1 },
            onSeek = { seeks += it },
            onScrub = { scrubChanges += 1 },
        )

        compose.onNodeWithContentDescription(str(R.string.player_cd_pause)).assertIsDisplayed()
        compose.onAllNodesWithContentDescription(str(R.string.player_cd_play)).assertCountEquals(0)
        compose.onNodeWithContentDescription(str(R.string.player_cd_pause)).performClick()
        assertEquals(1, toggles)

        compose.onNodeWithText(str(R.string.player_seek_back)).performClick()
        assertEquals(15_000L, seeks.last())

        ticker.positionMs.longValue = 5_000L
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_seek_back)).performClick()
        assertEquals(0L, seeks.last())

        ticker.positionMs.longValue = 25_000L
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_seek_forward)).performClick()
        assertEquals(35_000L, seeks.last())

        val slider = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress))
        slider.assertIsEnabled()
        slider.performSemanticsAction(SemanticsActions.SetProgress) { setProgress ->
            setProgress(10_000f)
        }
        compose.waitForIdle()
        assertEquals(10_000L, seeks.last())

        val beforeSwipe = seeks.size
        val scrubBeforeSwipe = scrubChanges
        slider.performTouchInput {
            swipe(
                Offset(width * 0.42f, height * 0.5f),
                Offset(width * 0.9f, height * 0.5f),
                durationMillis = 300L,
            )
        }
        compose.waitForIdle()
        assertTrue(
            "slider drag must update scrub progress, bounds=${slider.fetchSemanticsNode().boundsInRoot}",
            scrubChanges > scrubBeforeSwipe,
        )
        assertTrue("slider swipe must complete with a seek", seeks.size > beforeSwipe)
        assertTrue(seeks.last() in 0L..60_000L)
    }

    @Test
    fun `zero duration disables slider and shows play action`() {
        var toggles = 0
        val seeks = mutableListOf<Long>()
        ticker.durationMs.longValue = 0L
        ticker.positionMs.longValue = 0L
        ticker.isPlaying.value = false
        render(
            uri = Uri.parse("content://movie/1"),
            controlsVisible = true,
            onTogglePlay = { toggles += 1 },
            onSeek = { seeks += it },
        )
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(str(R.string.player_cd_play)).assertIsDisplayed().performClick()
        assertEquals(1, toggles)
        assertTrue(seeks.isEmpty())
    }

    @Test
    fun `first rendered frame adds marker for selected uri only`() {
        render(uri = Uri.parse("content://movie/1"), controlsVisible = false)
        compose.onAllNodesWithTag("trainchat_video_frame_1_7").assertCountEquals(0)

        player.dispatchFirstFrame()
        compose.waitForIdle()
        compose.onNodeWithTag("trainchat_video_frame_1_7").assertExists()
        compose.onNodeWithContentDescription(str(R.string.common_video_name)).assertIsDisplayed()
    }

    @Test
    fun `rendered frame without movie does not add frame marker`() {
        render(uri = null, controlsVisible = false)
        player.dispatchFirstFrame()
        compose.waitForIdle()
        compose.onAllNodesWithTag("trainchat_video_frame_1_7").assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_choose_movie)).assertIsDisplayed()
    }

    @Test
    fun `clearing selected uri releases player view and restores chooser`() {
        val uri = mutableStateOf<Uri?>(Uri.parse("content://movie/1"))
        compose.setContent {
            TrainChatTheme {
                VideoArea(
                    player = player.proxy,
                    playerToken = 1L,
                    frameGeneration = 1L,
                    uri = uri.value,
                    mismatchLabel = null,
                    playerError = null,
                    ticker = ticker,
                    controlsVisible = false,
                    onTap = {},
                    onTogglePlay = {},
                    onSeek = {},
                    onOpenLibrary = {},
                    onRetryError = {},
                    landscape = false,
                )
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.common_choose_movie)).assertCountEquals(0)

        uri.value = null
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_choose_movie)).assertIsDisplayed()
    }
}
