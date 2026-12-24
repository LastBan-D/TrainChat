package dev.trainchat.ui.create

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.theme.TrainChatTheme
import java.util.Base64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for QR card Wi-Fi/address/show-code/copy flows. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class CreateRoomQrCardCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { 5 })

    @Before
    fun setUp() = initCoverageUiEnvironment()

    @After
    fun tearDown() {
        context.getSystemService(ClipboardManager::class.java)?.clearPrimaryClip()
        resetCoverageUiEnvironment()
    }

    private fun clipboardText(): String? {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = manager.primaryClip ?: return null
        return clip.getItemAt(0).text?.toString()
    }

    private fun payload(wifiSsid: String? = null, hostAddress: String? = null) = PairingPayload(
        port = 5555,
        pskBase64 = psk,
        displayName = "Зал",
        wifiSsid = wifiSsid,
        wifiPassword = if (wifiSsid != null) "пароль" else null,
        hostAddress = hostAddress,
    )

    private fun render(payload: PairingPayload, addresses: List<String>, showCode: Boolean, onChange: (Boolean) -> Unit) {
        compose.setContent {
            TrainChatTheme {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    CreateRoomQrCard(
                        payload = payload,
                        addresses = addresses,
                        showCode = showCode,
                        onShowCodeChange = onChange,
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `hotspot card shows wifi label and offers showing the manual code`() {
        var showCodeChange: Boolean? = null
        val payload = payload(wifiSsid = "TrainChat-AB")
        render(payload, listOf("192.168.4.1"), showCode = false, onChange = { showCodeChange = it })

        compose.onNodeWithText(str(R.string.create_qr_caption)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_wifi_label, "TrainChat-AB")).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("192.168.4.1").assertCountEquals(0)
        compose.onNodeWithText(str(R.string.create_show_code)).performScrollTo().performClick()
        assertEquals("must request showing manual code", true, showCodeChange)
        compose.onAllNodesWithText(str(R.string.create_manual_code_hint)).assertCountEquals(0)
    }

    @Test
    fun `shared network card shows address manual code and copy action`() {
        var showCodeChange: Boolean? = null
        val payload = payload(hostAddress = "192.168.1.10")
        render(payload, listOf("192.168.1.10"), showCode = true, onChange = { showCodeChange = it })

        compose.onNodeWithText("192.168.1.10").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_manual_code_hint)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(payload.encode()).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_copy_code)).performScrollTo().performClick()
        assertEquals("copy must put the room code into the clipboard", payload.encode(), clipboardText())
        compose.onNodeWithText(str(R.string.create_hide_code)).performScrollTo().performClick()
        assertEquals("must request hiding manual code", false, showCodeChange)
    }

    @Test
    fun `card without addresses or wifi renders code caption only`() {
        val payload = payload()
        render(payload, emptyList(), showCode = false, onChange = {})

        compose.onNodeWithText(str(R.string.create_key_label, payload.fingerprint())).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_code_warning)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_show_code)).performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.create_manual_code_hint)).assertCountEquals(0)
    }
}
