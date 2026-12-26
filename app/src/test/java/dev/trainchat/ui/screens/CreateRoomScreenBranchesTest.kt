package dev.trainchat.ui.screens

import android.content.Context
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.ui.theme.TrainChatTheme
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for CreateRoomScreen driven through real AppGraph connection status. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class CreateRoomScreenBranchesTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private var scenario: ActivityScenario<MainActivity>? = null

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun str(id: Int) = context.getString(id)

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        AppGraph.init(context)
    }

    @After
    fun tearDown() {
        scenario?.close()
        scenario = null
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
    }

    private fun render(status: ConnectionStatus, onBack: () -> Unit = {}) {
        AppGraph.connection.setStatusForTest(status)
        val launched = ActivityScenario.launch(MainActivity::class.java)
        scenario = launched
        launched.onActivity { activity ->
            activity.setContent {
                TrainChatTheme { CreateRoomScreen(onBack = onBack) }
            }
        }
        compose.waitForIdle()
    }

    private fun scrollToText(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    @Test
    fun `idle screen offers hotspot and shared network`() {
        render(ConnectionStatus.Idle)
        compose.onNodeWithText(str(R.string.create_how_to_title)).assertIsDisplayed()
        scrollToText(str(R.string.create_hotspot))
        compose.onNodeWithText(str(R.string.create_hotspot)).assertIsDisplayed()
        scrollToText(str(R.string.create_shared_network))
        compose.onNodeWithText(str(R.string.create_shared_network)).assertIsDisplayed()
    }

    @Test
    fun `back from idle create screen invokes callback`() {
        var back = false
        render(ConnectionStatus.Idle, onBack = { back = true })
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        assertTrue("back from idle create screen must propagate", back)
    }

    @Test
    fun `starting hotspot shows status pill`() {
        render(ConnectionStatus.StartingHotspot)
        scrollToText(str(R.string.status_starting_hotspot))
        compose.onNodeWithText(str(R.string.status_starting_hotspot)).assertIsDisplayed()
    }

    @Test
    fun `hosting shows status pill and close room dialog`() {
        render(ConnectionStatus.Hosting)
        scrollToText(str(R.string.common_room_open))
        compose.onNodeWithText(str(R.string.common_room_open)).assertIsDisplayed()
        scrollToText(str(R.string.action_close_room))
        compose.onNodeWithText(str(R.string.action_close_room)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_close_room_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.dialog_close_room_title)).assertCountEquals(0)
    }

    @Test
    fun `waiting approval shows approval card and leave confirmation`() {
        var back = false
        render(ConnectionStatus.WaitingApproval, onBack = { back = true })
        scrollToText(str(R.string.create_waiting_approval))
        compose.onNodeWithText(str(R.string.create_waiting_approval)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_leave_create_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        assertTrue("cancel must not leave screen", !back)
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_leave)).performClick()
        compose.waitForIdle()
        assertTrue("confirm must leave screen", back)
    }

    @Test
    fun `failed status shows generic message without permission settings button`() {
        render(ConnectionStatus.Failed)
        scrollToText(str(R.string.connection_failed_generic))
        compose.onNodeWithText(str(R.string.create_failed_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.connection_failed_generic)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_open_settings)).assertCountEquals(0)
    }

    @Test
    fun `connected status shows guest connected card and leave dialog on back`() {
        var back = false
        render(ConnectionStatus.Connected, onBack = { back = true })
        scrollToText(str(R.string.create_guest_connected))
        compose.onNodeWithText(str(R.string.create_guest_connected)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_leave_create_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_leave)).performClick()
        compose.waitForIdle()
        assertTrue("confirm must leave connected create screen", back)
    }
}
