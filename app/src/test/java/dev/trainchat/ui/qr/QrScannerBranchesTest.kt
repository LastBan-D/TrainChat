package dev.trainchat.ui.qr

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises QrScanner provider/camera failure degradation under Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class QrScannerBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `scanner stays displayed and emits no payload when camera is unavailable`() {
        val results = mutableListOf<String>()
        var errorCalls = 0
        compose.setContent {
            TrainChatTheme {
                QrScanner(
                    onResult = {
                        results += it
                        true
                    },
                    onError = { errorCalls += 1 },
                )
            }
        }
        compose.waitForIdle()
        compose.onRoot().assertIsDisplayed()
        assertTrue("no camera frame can decode a QR payload", results.isEmpty())
        assertTrue("camera failure must be reported at most once, got $errorCalls", errorCalls <= 1)
    }
}
