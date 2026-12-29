package dev.trainchat.ui.screens

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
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
import dev.trainchat.ui.coverageFakeExoPlayer
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.state.PlayerStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Extra PlayerScreen branches: back handling, fullscreen escape and chat dock states. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class PlayerScreenExtraBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: SwitchableTransport
    private lateinit var repository: ChatRepository

    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private val playerInstanceField = PlaybackController::class.java.getDeclaredField("instance").apply {
        isAccessible = true
    }

    @Before
    fun setUp() {
        SettingsStore.init(ApplicationProvider.getApplicationContext<Context>())
        MovieSelectionStore.clear()
        resetPlayerState()
        playerInstanceField.set(null, coverageFakeExoPlayer())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = SwitchableTransport(scope)
        repository = ChatRepository(
            transport = transport,
            scope = scope,
            expectedRoom = { "player-extra-room" },
        ).apply {
            start()
            runBlocking { switchRoom("player-extra-room") }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        MovieSelectionStore.clear()
        resetPlayerState()
        PlaybackController.release()
    }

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
        val sync = SyncEngine(transport = transport, scope = scope, isHost = { connection.isHost })
        return PlayerStateHolder(chat, connection, sync) {}
    }

    private fun render(
        connection: FakeConnectionStateView = FakeConnectionStateView(),
        onBack: () -> Unit = {},
        onFullscreenChange: (Boolean) -> Unit = {},
        onOpenChat: () -> Unit = {},
    ) {
        val state = holder(connection)
        compose.setContent {
            TrainChatTheme {
                PlayerScreen(
                    onBack = onBack,
                    onOpenChat = onOpenChat,
                    onOpenSettings = {},
                    onOpenDiagnostics = {},
                    onOpenLibrary = {},
                    onFullscreenChange = onFullscreenChange,
                    state = state,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun pressBack() {
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    @Test
    fun `system back hides chat dock first and leaves player on second back`() {
        var back = false
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        render(connection, onBack = { back = true })
        compose.onNodeWithText(str(R.string.player_open_chat)).assertIsDisplayed()

        pressBack()
        assertFalse("first back must only hide chat dock", back)
        compose.onNodeWithText(str(R.string.player_dock_open)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.player_open_chat)).assertCountEquals(0)

        pressBack()
        assertTrue("second back from hidden dock must leave player", back)
    }

    @Test
    fun `fullscreen back exits fullscreen before leaving player`() {
        var back = false
        val fullscreenChanges = mutableListOf<Boolean>()
        render(
            onBack = { back = true },
            onFullscreenChange = { fullscreenChanges += it },
        )
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText(str(R.string.player_menu_fullscreen)).performClick()
        compose.waitForIdle()
        assertTrue("fullscreen must be enabled", fullscreenChanges.lastOrNull() == true)

        pressBack()
        assertFalse("back from fullscreen must not leave player", back)
        assertTrue("fullscreen must be disabled", fullscreenChanges.lastOrNull() == false)
        compose.onNodeWithText(str(R.string.player_menu_fullscreen)).assertDoesNotExist()

        pressBack()
        assertTrue("back outside fullscreen must leave player", back)
    }

    @Test
    fun `connected chat button cycles dock states half full hidden and peek`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        render(connection)
        val chatIcon = compose.onNodeWithContentDescription(str(R.string.common_chat))

        chatIcon.assertIsDisplayed()
        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_more)).assertIsDisplayed()

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_dock_collapse)).assertIsDisplayed()

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_dock_open)).assertIsDisplayed()

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_dock_expand)).assertIsDisplayed()
    }

    @Test
    fun `landscape full chat allocates more width than half chat`() {
        val dockState = mutableStateOf(ChatDockState.Half)
        val size = mutableStateOf(800 to 400)
        compose.setContent {
            TrainChatTheme {
                Box(Modifier.width(size.value.first.dp).height(size.value.second.dp)) {
                    PlayerLayout(
                        landscape = true,
                        inRoom = true,
                        chatState = dockState.value,
                        videoPanel = { Box(it.testTag("video-allocation")) },
                        chatPanel = { Box(it.testTag("chat-allocation")) },
                    )
                }
            }
        }
        compose.waitForIdle()
        for (window in listOf(400 to 300, 480 to 320, 800 to 400)) {
            var previous = 0f
            for (state in listOf(ChatDockState.Peek, ChatDockState.Half, ChatDockState.Full)) {
                compose.runOnIdle {
                    size.value = window
                    dockState.value = state
                }
                compose.waitForIdle()
                val video = compose.onNodeWithTag("video-allocation").fetchSemanticsNode().boundsInRoot.width
                val chat = compose.onNodeWithTag("chat-allocation").fetchSemanticsNode().boundsInRoot.width
                assertTrue("video visible at $window $state", video > 0f)
                assertTrue("chat grows at $window $state", chat > previous)
                previous = chat
            }
        }
    }

    @Test
    fun `dock draft survives hide and reopening but clears on room switch`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        render(connection)
        compose.onNodeWithContentDescription(str(R.string.common_chat)).performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextInput("Draft survives")
        compose.waitForIdle()

        compose.onNodeWithContentDescription(str(R.string.common_chat)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_chat)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_chat)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_chat)).performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextContains("Draft survives")

        runBlocking { repository.switchRoom("player-extra-room-b") }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertTextContains("")
    }

    @Test
    fun `offline room chat icon opens hidden dock to half and shows offline notice`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Reconnecting, peer = samplePeer("Аня"))
        render(connection)
        compose.onNodeWithText(str(R.string.player_chat_offline)).assertIsDisplayed()
        val chatIcon = compose.onNodeWithContentDescription(str(R.string.common_chat))

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_more)).assertIsDisplayed()

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_dock_collapse)).assertIsDisplayed()

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_dock_open)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.player_open_chat)).assertCountEquals(0)

        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_more)).assertIsDisplayed()
    }

    @Test
    fun `leaving and reentering room resets chat dock to peek`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        render(connection)
        val chatIcon = compose.onNodeWithContentDescription(str(R.string.common_chat))
        chatIcon.performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_more)).assertIsDisplayed()

        connection.status.value = ConnectionStatus.Idle
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.common_more)).assertCountEquals(0)

        connection.status.value = ConnectionStatus.Connected
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_dock_expand)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.player_open_chat)).assertIsDisplayed()
    }

    @Test
    fun `peer media without name shows generic mismatch label and link to library`() {
        MovieSelectionStore.select(
            Uri.parse("content://movie/1"),
            "Наш фильм",
            MediaInfo(name = "Наш фильм", sha256 = "a".repeat(64)),
            "rev1",
        )
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Connected,
            peer = samplePeer("Аня").copy(media = MediaInfo(name = "   ", sha256 = "b".repeat(64))),
        )
        render(connection)
        compose.onNodeWithText(str(R.string.player_mismatch_generic)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_open_library)).assertIsDisplayed()
    }
}
