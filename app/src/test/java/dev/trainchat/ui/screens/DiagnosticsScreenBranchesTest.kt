package dev.trainchat.ui.screens

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.connect.startLoopback
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.appGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.ui.theme.TrainChatTheme
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Full coverage for DiagnosticsScreen rows, share intent and back navigation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class DiagnosticsScreenBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        appGraph.resetForTests()
        mediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        DiagnosticsLog.clear()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        appGraph.init(context)
        SettingsStore.audioOffsetMs = 0L
    }

    @After
    fun tearDown() {
        appGraph.resetForTests()
        mediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        DiagnosticsLog.clear()
    }

    private fun render(onBack: () -> Unit = {}) {
        compose.setContent {
            TrainChatTheme {
                DiagnosticsScreen(onBack = onBack)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `idle diagnostics shows guest role fallback values labels and back action`() {
        var back = false
        appGraph.connection.setStatusForTest(ConnectionStatus.Idle)
        render(onBack = { back = true })

        compose.onNodeWithText(str(R.string.common_diagnostics)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.status_idle)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_row_connection)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_row_peer)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_row_role)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_role_guest)).assertIsDisplayed()
        compose.onAllNodesWithText("—").assertCountEquals(2)
        compose.onNodeWithText(str(R.string.diag_row_addresses)).assertIsDisplayed()
        val networkPrefix = str(R.string.diag_network_count, 0).substringBefore("0")
        compose.onNodeWithText(networkPrefix, substring = true).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_no_samples)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.format_milliseconds, 0L)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_no_connection_hint)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_log_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_log_shared_note)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_back)).performClick()
        assertTrue("back action must propagate", back)
    }

    @Test
    fun `connected diagnostics reports connected peer and hides peer placeholder`() {
        appGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        render()
        compose.onNodeWithText(str(R.string.common_connected)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.diag_peer_connected)).assertIsDisplayed()
        compose.onAllNodesWithText("—").assertCountEquals(1)
        compose.onNodeWithText(str(R.string.diag_role_guest)).assertIsDisplayed()
    }

    @Test
    fun `hosting diagnostics reports host role`() {
        appGraph.connection.startLoopback(port = 0, bindHost = "127.0.0.1")
        render()
        compose.onNodeWithText(str(R.string.diag_role_host)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.diag_role_guest)).assertCountEquals(0)
    }

    @Test
    fun `share log opens chooser with masked diagnostics text and subject`() {
        appGraph.connection.setStatusForTest(ConnectionStatus.Idle)
        DiagnosticsLog.add("peer 192.168.1.25 SSID=HomeWiFi")
        render()
        compose.onNodeWithText(str(R.string.diag_share_log)).performClick()

        compose.activityRule.scenario.onActivity { activity ->
            val chooser = shadowOf(activity).nextStartedActivity
            assertNotNull("chooser intent must be started", chooser)
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertEquals(str(R.string.diag_share_chooser), chooser.getStringExtra(Intent.EXTRA_TITLE))
            val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            assertNotNull("chooser must wrap ACTION_SEND intent", send)
            assertEquals(Intent.ACTION_SEND, send?.action)
            assertEquals("text/plain", send?.type)
            assertEquals(str(R.string.diag_share_subject), send?.getStringExtra(Intent.EXTRA_SUBJECT))
            val text = send?.getStringExtra(Intent.EXTRA_TEXT)
            assertNotNull("shared log text must be present", text)
            assertTrue("shared log must contain masked address", text?.contains("[IP]") == true)
            assertFalse("shared log must not leak raw address", text?.contains("192.168.1.25") == true)
            assertFalse("shared log must not leak raw SSID", text?.contains("HomeWiFi") == true)
        }
    }
}
