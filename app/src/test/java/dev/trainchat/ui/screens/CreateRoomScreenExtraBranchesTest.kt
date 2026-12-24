package dev.trainchat.ui.screens

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.ui.theme.TrainChatTheme
import java.time.Duration
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Extra CreateRoomScreen branches: wifi denial, active close confirmation, failure settings, back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class CreateRoomScreenExtraBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        AppGraph.init(context)
    }

    @After
    fun tearDown() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
    }

    private fun render(status: ConnectionStatus, onBack: () -> Unit = {}) {
        AppGraph.connection.setStatusForTest(status)
        compose.setContent {
            TrainChatTheme {
                CreateRoomScreen(onBack = onBack)
            }
        }
        compose.waitForIdle()
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `hotspot permission denial shows notice and opens app settings`() {
        render(ConnectionStatus.Idle)
        scrollTo(str(R.string.create_hotspot))
        compose.onNodeWithText(str(R.string.create_hotspot)).performClick()
        compose.waitForIdle()

        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("wifi permission request must launch", started)
            val requested = started.intent
                .getStringArrayExtra("androidx.activity.result.contract.extra.PERMISSIONS")
                ?.toList()
            assertEquals(listOf(Manifest.permission.NEARBY_WIFI_DEVICES), requested)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.create_no_wifi_permission)).assertIsDisplayed()
        scrollTo(str(R.string.common_open_settings))
        compose.onNodeWithText(str(R.string.common_open_settings)).performClick()
        compose.activityRule.scenario.onActivity { activity ->
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull("settings intent must start", intent)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals("package:${activity.packageName}", intent.dataString)
        }
    }

    @Test
    fun `hotspot start failure without wifi permission shows permission failure card`() {
        render(ConnectionStatus.Idle)
        compose.runOnIdle { AppGraph.connection.startHosting(createHotspot = true) }
        waitForText(str(R.string.connection_wifi_permission))
        compose.onNodeWithText(str(R.string.connection_wifi_permission)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_failed_title)).assertIsDisplayed()
        scrollTo(str(R.string.common_open_settings))
        compose.onNodeWithText(str(R.string.common_open_settings)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_open_settings)).performClick()
        compose.activityRule.scenario.onActivity { activity ->
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull("settings intent must start", intent)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        }
    }

    @Test
    fun `shared network button starts hosting and leaves idle status`() {
        render(ConnectionStatus.Idle)
        scrollTo(str(R.string.create_shared_network))
        compose.onNodeWithText(str(R.string.create_shared_network)).performClick()
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 5_000) { AppGraph.connection.status.value != ConnectionStatus.Idle }
        assertTrue(
            "shared network must start hosting attempt",
            AppGraph.connection.status.value != ConnectionStatus.Idle,
        )
    }

    @Test
    fun `confirming close room calls closeRoom and navigates back`() {
        var back = false
        render(ConnectionStatus.Hosting, onBack = { back = true })
        scrollTo(str(R.string.action_close_room))
        compose.onNodeWithText(str(R.string.action_close_room)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_close_room_title)).assertIsDisplayed()

        compose.onNode(
            hasText(str(R.string.action_close_room)) and hasAnyAncestor(isDialog()),
        ).performClick()
        compose.waitForIdle()
        assertTrue("confirm close must navigate back", back)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
        assertEquals("closeRoom must disconnect the room", ConnectionStatus.Idle, AppGraph.connection.status.value)
    }

    @Test
    fun `system back from idle leaves screen and from active asks confirmation`() {
        var backCount = 0
        render(ConnectionStatus.Idle, onBack = { backCount += 1 })
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals("idle back must navigate immediately", 1, backCount)

        AppGraph.connection.setStatusForTest(ConnectionStatus.Hosting)
        compose.waitForIdle()
        compose.activityRule.scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_leave_create_title)).assertIsDisplayed()
        assertEquals("active back must wait for confirmation", 1, backCount)
        compose.onNodeWithText(str(R.string.common_leave)).performClick()
        compose.waitForIdle()
        assertEquals("confirming leave must navigate back", 2, backCount)
    }

    @Test
    fun `wifi permission is not requested when already granted on hotspot click`() {
        shadowOf(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(compose.activity).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        render(ConnectionStatus.Idle)
        scrollTo(str(R.string.create_hotspot))
        compose.onNodeWithText(str(R.string.create_hotspot)).performClick()
        compose.waitForIdle()
        // With permission granted the screen must go straight to hosting, never
        // showing the permission-denied notice.
        compose.onAllNodesWithText(str(R.string.create_no_wifi_permission)).assertCountEquals(0)
        compose.waitUntil(timeoutMillis = 5_000) { AppGraph.connection.status.value != ConnectionStatus.Idle }
    }
}
