package dev.trainchat.ui.screens

import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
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
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.MediaInfo
import dev.trainchat.sync.SyncEngine
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.state.PlayerStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import java.lang.reflect.Proxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Branch coverage for PlayerScreen: empty selection, menu, media mismatch and chat dock. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class PlayerScreenBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: SwitchableTransport
    private lateinit var repository: ChatRepository
    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private val playerInstanceField = PlaybackController::class.java.getDeclaredField("instance").apply {
        isAccessible = true
    }

    /**
     * Real ExoPlayer.release() hangs under the paused Compose/Robolectric looper
     * on CI, so PlayerScreen must receive a lightweight proxy through the
     * process-wide PlaybackController seam.
     */
    private fun fakeExoPlayer(): ExoPlayer = Proxy.newProxyInstance(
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
            "toString" -> "PlayerScreenFakeExoPlayer"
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

    @Before
    fun setUp() {
        SettingsStore.init(ApplicationProvider.getApplicationContext<Context>())
        MovieSelectionStore.clear()
        resetPlayerState()
        playerInstanceField.set(null, fakeExoPlayer())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = SwitchableTransport(scope)
        repository = ChatRepository(transport = transport, scope = scope, expectedRoom = { "player-room" }).apply {
            start()
            runBlocking { switchRoom("player-room") }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        MovieSelectionStore.clear()
        resetPlayerState()
        PlaybackController.release()
    }

    // The sandbox ends with this class: an unreleased ExoPlayer is torn down by
    // Robolectric and a stale instance makes the next class's release() hang.
    private fun resetPlayerState() {
        PlaybackController.peek()?.let { player ->
            player.clearMediaItems()
            player.playWhenReady = false
            player.setPlaybackSpeed(1f)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun holder(connection: FakeConnectionStateView): PlayerStateHolder {
        val chat = ChatStateStore(repository, connection, transport)
        val sync = SyncEngine(transport = transport, scope = scope, isHost = { false })
        return PlayerStateHolder(chat, connection, sync) {}
    }

    private fun render(
        connection: FakeConnectionStateView = FakeConnectionStateView(),
        onOpenChat: () -> Unit = {},
        onOpenLibrary: () -> Unit = {},
        onOpenSettings: () -> Unit = {},
        onOpenDiagnostics: () -> Unit = {},
        onFullscreenChange: (Boolean) -> Unit = {},
        onBack: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                PlayerScreen(
                    onBack = onBack,
                    onOpenChat = onOpenChat,
                    onOpenSettings = onOpenSettings,
                    onOpenDiagnostics = onOpenDiagnostics,
                    onOpenLibrary = onOpenLibrary,
                    onFullscreenChange = onFullscreenChange,
                    state = holder(connection),
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `no movie selected shows choose movie and opens library`() {
        var opened = false
        render(onOpenLibrary = { opened = true })
        compose.onNodeWithText(str(R.string.common_choose_movie)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_open_library)).performClick()
        assertTrue("empty player must open library", opened)
    }

    @Test
    fun `toolbar back exits fullscreen before leaving the player`() {
        var exits = 0
        val fullscreenChanges = mutableListOf<Boolean>()
        render(onFullscreenChange = { fullscreenChanges += it }, onBack = { exits++ })

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText(str(R.string.player_menu_fullscreen)).performClick()
        compose.waitForIdle()
        assertTrue(fullscreenChanges.last())

        compose.onNodeWithText(str(R.string.common_back)).performClick()
        compose.waitForIdle()
        assertFalse(fullscreenChanges.last())
        assertEquals(0, exits)

        compose.onNodeWithText(str(R.string.common_back)).performClick()
        assertEquals(1, exits)
    }

    @Test
    fun `menu exposes fullscreen settings diagnostics and library actions`() {
        var openedSettings = false
        var openedDiagnostics = false
        var openedLibrary = false
        val fullscreenChanges = mutableListOf<Boolean>()
        render(
            onOpenSettings = { openedSettings = true },
            onOpenDiagnostics = { openedDiagnostics = true },
            onOpenLibrary = { openedLibrary = true },
            onFullscreenChange = { fullscreenChanges += it },
        )
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText(str(R.string.player_menu_fullscreen)).performClick()
        compose.waitForIdle()
        assertTrue("fullscreen entry must enable fullscreen", fullscreenChanges.lastOrNull() == true)

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText(str(R.string.player_menu_exit_fullscreen)).performClick()
        compose.waitForIdle()
        assertTrue("fullscreen exit must be reported", fullscreenChanges.lastOrNull() == false)

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText(str(R.string.player_menu_settings)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText(str(R.string.common_diagnostics)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNode(hasText(str(R.string.common_open_library)) and hasAnyAncestor(isPopup())).performClick()
        compose.waitForIdle()
        assertTrue("settings menu item must propagate", openedSettings)
        assertTrue("diagnostics menu item must propagate", openedDiagnostics)
        assertTrue("library menu item must propagate", openedLibrary)
    }

    @Test
    fun `selected movie with mismatched peer media renders named mismatch banner`() {
        MovieSelectionStore.select(
            android.net.Uri.parse("content://movie/1"),
            "Наш фильм",
            MediaInfo(name = "Наш фильм", sha256 = "a".repeat(64)),
            "rev1",
        )
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Connected,
            peer = samplePeer("Аня").copy(media = MediaInfo(name = "Другой фильм", sha256 = "b".repeat(64))),
        )
        render(connection = connection)
        compose.onNodeWithText(str(R.string.player_mismatch_peer, "Другой фильм")).assertIsDisplayed()
    }

    @Test
    fun `connected room renders chat dock and opens full chat`() {
        var openedChat = false
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        render(connection = connection, onOpenChat = { openedChat = true })
        compose.onNodeWithText(str(R.string.player_dock_expand)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_open_full_chat)).performClick()
        assertTrue("full chat action must propagate", openedChat)
    }

    @Test
    fun `idle player has no chat dock`() {
        render()
        compose.onAllNodesWithText(str(R.string.player_dock_expand)).assertCountEquals(0)
    }
}
