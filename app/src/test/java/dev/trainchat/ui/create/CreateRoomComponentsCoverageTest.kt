package dev.trainchat.ui.create

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class CreateRoomComponentsCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    @Test
    fun `waiting approval renders its explanation`() {
        compose.setContent { TrainChatTheme { CreateWaitingApproval() } }
        compose.onNodeWithText(str(R.string.create_waiting_approval)).assertIsDisplayed()
    }

    @Test
    fun `failed card without permission renders message and hides settings button`() {
        compose.setContent {
            TrainChatTheme { CreateFailedCard(message = "boom", needsPermission = false, onOpenSettings = {}) }
        }
        compose.onNodeWithText(str(R.string.create_failed_title)).assertIsDisplayed()
        compose.onNodeWithText("boom").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_open_settings)).assertCountEquals(0)
    }

    @Test
    fun `failed card with permission renders settings button that invokes callback`() {
        var settingsOpened = false
        compose.setContent {
            TrainChatTheme {
                CreateFailedCard(message = "boom", needsPermission = true, onOpenSettings = { settingsOpened = true })
            }
        }
        compose.onNodeWithText(str(R.string.create_failed_title)).assertIsDisplayed()
        compose.onNodeWithText("boom").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_open_settings)).performClick()
        assertTrue("settings action must propagate", settingsOpened)
    }

    @Test
    fun `guest connected card renders and opens the room`() {
        var roomOpened = false
        compose.setContent {
            TrainChatTheme { CreateGuestConnectedCard(onOpenRoom = { roomOpened = true }) }
        }
        compose.onNodeWithText(str(R.string.create_guest_connected)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.create_guest_connected_body)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_open_room)).performClick()
        assertTrue("open room action must propagate", roomOpened)
    }
}
