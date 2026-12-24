package dev.trainchat.ui.screens

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.sampleFailure
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.JoinStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Branch coverage for JoinRoomScreen: permissions, advanced forms, status cards and retry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class JoinRoomScreenBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        initCoverageUiEnvironment()
    }

    @After
    fun tearDown() {
        resetCoverageUiEnvironment()
    }

    private fun grantWifi() {
        shadowOf(app).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        shadowOf(compose.activity).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
    }

    private fun grantWifiAndCamera() {
        val permissions = arrayOf(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.CAMERA,
        )
        shadowOf(app).grantPermissions(*permissions)
        shadowOf(compose.activity).grantPermissions(*permissions)
    }

    private fun payload(hasWifi: Boolean = false, name: String = "Зал") = PairingPayload(
        port = 8988,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
        displayName = name,
        wifiSsid = if (hasWifi) "TrainChat-AB" else null,
        wifiPassword = if (hasWifi) "password1" else null,
        hostAddress = if (hasWifi) null else "192.168.1.10",
    )

    private fun render(
        connection: FakeConnectionStateView,
        onBack: () -> Unit = {},
        onOpenChat: () -> Unit = {},
        onOpenWatch: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                JoinRoomScreen(
                    onBack = onBack,
                    onOpenChat = onOpenChat,
                    onOpenWatch = onOpenWatch,
                    state = JoinStateHolder(connection),
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `connected status renders connected card and forwards watch and chat actions`() {
        var watch = false
        var chat = false
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        render(connection, onOpenWatch = { watch = true }, onOpenChat = { chat = true })

        compose.onNodeWithText(str(R.string.join_history_warning)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_connected)).assertIsDisplayed()
        compose.onNodeWithText("Аня").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_watch)).performClick()
        compose.onNodeWithText(str(R.string.common_chat)).performClick()
        assertTrue("watch action must propagate", watch)
        assertTrue("chat action must propagate", chat)
    }

    @Test
    fun `connecting status shows network label and connecting hint`() {
        grantWifiAndCamera()
        val payload = payload(hasWifi = true)
        val connection = FakeConnectionStateView(status = ConnectionStatus.Searching, lastPayload = payload)
        render(connection)

        compose.onNodeWithText(str(R.string.join_history_warning)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_hotspot_room)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_searching)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_wifi_prompt)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.join_show_advanced)).assertCountEquals(1)
    }

    @Test
    fun `advanced form validates manual address and joins at entered host`() {
        grantWifiAndCamera()
        val payload = payload(hasWifi = false)
        val connection = FakeConnectionStateView(status = ConnectionStatus.Searching, lastPayload = payload)
        render(connection)
        compose.onNodeWithText(str(R.string.join_shared_wifi)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.join_show_advanced)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_hide_advanced)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_no_camera_hint)).assertIsDisplayed()

        val manualField = compose.onAllNodes(hasSetTextAction())[0]
        manualField.performTextInput("bad host!")
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_invalid_address)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_by_address)).assertIsNotEnabled()

        manualField.performTextReplacement("192.168.1.20")
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_by_address)).performClick()
        val joined = connection.joinedAddress
        assertNotNull("manual join must call joinAt", joined)
        assertEquals(payload, joined?.first)
        assertEquals("192.168.1.20", joined?.second)

        compose.onNodeWithText(str(R.string.join_hide_advanced)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.join_no_camera_hint)).assertCountEquals(0)
    }

    @Test
    fun `room code form rejects malformed code and accepts valid pairing payload`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Idle)
        render(connection)
        compose.onNodeWithText(str(R.string.join_hide_advanced)).assertIsDisplayed()

        val codeField = compose.onAllNodes(hasSetTextAction())[1]
        codeField.performTextInput("5|5555|bad-secret-value")
        compose.onNodeWithText(str(R.string.join_by_code)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_bad_code)).assertIsDisplayed()
        assertNull("malformed code must not join", connection.joinedPayload)

        val valid = payload()
        codeField.performTextReplacement(valid.encode())
        compose.onNodeWithText(str(R.string.join_by_code)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.join_bad_code)).assertCountEquals(0)
        assertEquals(valid, connection.joinedPayload)
    }

    @Test
    fun `failed permission error shows settings and retry joins stored payload`() {
        grantWifi()
        val payload = payload(hasWifi = false)
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Failed,
            failure = sampleFailure(ConnectionFailureKind.PERMISSION, "Нужен Wi-Fi"),
            lastPayload = payload,
            error = "Нужен Wi-Fi",
        )
        render(connection)
        compose.onNodeWithText(str(R.string.join_shared_wifi)).assertIsDisplayed()
        compose.onNodeWithText("Нужен Wi-Fi").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_settings)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_settings)).performClick()
        compose.activityRule.scenario.onActivity { activity ->
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull("settings intent must be started", intent)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals("package:${activity.packageName}", intent.dataString)
        }

        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        assertEquals("retry must rejoin the stored payload", payload, connection.joinedPayload)
    }

    @Test
    fun `failed connection without payload shows generic message and disabled retry`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Failed, lastPayload = null)
        render(connection)
        compose.onNodeWithText(str(R.string.connection_failed_generic)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_settings)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_retry)).assertIsNotEnabled()
    }

    @Test
    fun `resumed denied wifi permission shows permission card and allow relaunches request`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Idle)
        render(connection)
        compose.onNodeWithText(str(R.string.join_wifi_permission_title)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.join_checking_permissions)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_open_settings)).assertIsDisplayed()

        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("initial wifi permission request must launch", started)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_wifi_permission_title)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_allow)).performClick()
        compose.waitForIdle()
        compose.activityRule.scenario.onActivity { activity ->
            assertNotNull(
                "allow must launch a new wifi permission request",
                shadowOf(activity).getNextStartedActivityForResult(),
            )
        }
        compose.onAllNodesWithText(str(R.string.join_checking_permissions)).assertCountEquals(1)
        compose.onAllNodesWithText(str(R.string.join_wifi_permission_title)).assertCountEquals(0)
    }

    @Test
    fun `denied camera permission shows camera card scan error and advanced forms`() {
        grantWifi()
        val connection = FakeConnectionStateView(status = ConnectionStatus.Idle)
        render(connection)
        compose.onAllNodesWithText(str(R.string.join_scan_hint)).assertCountEquals(0)

        var requestIntent: android.content.Intent? = null
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).getNextStartedActivityForResult()
            assertNotNull("camera permission must be requested", started)
            requestIntent = started.intent
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_CANCELED, null)
        }
        assertNotNull(requestIntent)
        compose.waitForIdle()

        compose.onNodeWithText(str(R.string.join_camera_permission_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_camera_denied)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_no_camera_hint)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_allow)).performClick()
        compose.activityRule.scenario.onActivity { activity ->
            assertNotNull(
                "camera retry must launch another permission request",
                shadowOf(activity).peekNextStartedActivityForResult(),
            )
        }
    }

    @Test
    fun `granted permissions render qr scanner section without permission cards`() {
        grantWifiAndCamera()
        val connection = FakeConnectionStateView(status = ConnectionStatus.Idle)
        render(connection)

        compose.onNodeWithText(str(R.string.join_scan_hint)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.join_checking_permissions)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.join_wifi_permission_title)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.join_camera_permission_title)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.join_history_warning)).assertCountEquals(0)
    }
}
