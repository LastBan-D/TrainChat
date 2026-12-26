package dev.trainchat.ui.qr

import android.content.Context
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class QrCodeCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    @Test
    fun `qr code renders progress then bitmap`() {
        val description = str(R.string.lib_qr_description)
        compose.setContent { TrainChatTheme { QrCode(content = "payload", sizePx = 64, modifier = Modifier.size(64.dp)) } }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithContentDescription(description).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(description).assertIsDisplayed()
    }

    @Test
    fun `qr code handles too large content`() {
        val description = str(R.string.lib_qr_description)
        val error = str(R.string.create_qr_failed)
        compose.setContent { TrainChatTheme { QrCode(content = "x".repeat(10_000), sizePx = 64, modifier = Modifier.size(64.dp)) } }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onNodeWithText(error).isDisplayed()
        }
        compose.onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)).assertDoesNotExist()
        compose.onAllNodesWithContentDescription(description).assertCountEquals(0)
    }
}
