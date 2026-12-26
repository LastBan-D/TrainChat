package dev.trainchat.ui.player

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for PlayerTopBar connection phases, participants, unread badge and drift sign. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class PlayerTopBarStatesCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun renderTopBar(
        status: ConnectionStatus = ConnectionStatus.Connected,
        isHost: Boolean = true,
        syncErrorMs: Long? = null,
        participantCount: Int = 0,
        unread: Int = 0,
        onBack: () -> Unit = {},
        onMenu: () -> Unit = {},
        onChat: () -> Unit = {},
    ): Pair<MutableState<ConnectionStatus>, MutableState<Long?>> {
        val statusState = mutableStateOf(status)
        val errorState = mutableStateOf(syncErrorMs)
        compose.setContent {
            TrainChatTheme {
                PlayerTopBar(
                    title = "Movie",
                    status = statusState.value,
                    participantCount = participantCount,
                    syncError = errorState,
                    isHost = isHost,
                    mediaMismatch = false,
                    mediaInsufficient = false,
                    onBack = onBack,
                    onMenu = onMenu,
                    onChat = onChat,
                    unread = unread,
                    menuContent = { Text("MenuContent") },
                )
            }
        }
        compose.waitForIdle()
        return statusState to errorState
    }

    @Test
    fun `connected host renders positive negative and zero drift labels with signs`() {
        val (_, errorState) = renderTopBar(status = ConnectionStatus.Connected, syncErrorMs = 500L, participantCount = 2)
        compose.onNodeWithText(str(R.string.player_sync_drift, "Синхронно", "+", 500L)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.player_participants_count, 2)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.player_participants_count, 2)).assertDoesNotExist()

        errorState.value = -250L
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_sync_drift, "Синхронно", "", -250L)).assertIsDisplayed()

        errorState.value = 0L
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.player_sync_drift, "Синхронно", "", 0L)).assertIsDisplayed()
    }

    @Test
    fun `back menu chat callbacks propagate and unread badge counts down`() {
        var backs = 0
        var menus = 0
        var chats = 0
        renderTopBar(
            status = ConnectionStatus.Connected,
            unread = 3,
            onBack = { backs += 1 },
            onMenu = { menus += 1 },
            onChat = { chats += 1 },
        )
        compose.onNodeWithText("3", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        compose.onNodeWithContentDescription(str(R.string.common_chat)).performClick()
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText("MenuContent").assertIsDisplayed()
        assertEquals(1, backs)
        assertEquals(1, chats)
        assertEquals(1, menus)
    }

    @Test
    fun `reconnecting connecting and handshaking statuses show catching label`() {
        val (statusState, _) = renderTopBar(status = ConnectionStatus.Reconnecting)
        compose.onNodeWithText(str(R.string.player_sync_catching)).assertIsDisplayed()
        for (status in listOf(ConnectionStatus.Connecting, ConnectionStatus.Handshaking)) {
            statusState.value = status
            compose.waitForIdle()
            compose.onNodeWithText(str(R.string.player_sync_catching)).assertIsDisplayed()
        }
        statusState.value = ConnectionStatus.Connected
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.player_sync_catching)).assertCountEquals(0)
    }

    @Test
    fun `idle status hides room controls while keeping back and menu`() {
        var backs = 0
        var menus = 0
        renderTopBar(
            status = ConnectionStatus.Idle,
            participantCount = 4,
            unread = 7,
            onBack = { backs += 1 },
            onMenu = { menus += 1 },
        )
        compose.onAllNodesWithContentDescription(str(R.string.common_chat)).assertCountEquals(0)
        compose.onAllNodesWithContentDescription(str(R.string.player_participants_count, 4)).assertCountEquals(0)
        compose.onAllNodesWithText("7", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.common_no_connection)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.onNodeWithText("MenuContent").assertIsDisplayed()
        assertEquals(1, backs)
        assertEquals(1, menus)
    }
}
