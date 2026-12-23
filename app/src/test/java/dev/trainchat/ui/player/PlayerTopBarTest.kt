package dev.trainchat.ui.player

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class PlayerTopBarTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private fun setTopBar(
        status: ConnectionStatus = ConnectionStatus.Connected,
        isHost: Boolean = true,
        mediaMismatch: Boolean = false,
        mediaInsufficient: Boolean = false,
        syncErrorMs: Long? = 500L,
    ) {
        val syncError = mutableStateOf(syncErrorMs)
        composeTestRule.setContent {
            TrainChatTheme {
                PlayerTopBar(
                    title = "Movie",
                    status = status,
                    participantCount = 0,
                    syncError = syncError,
                    isHost = isHost,
                    mediaMismatch = mediaMismatch,
                    mediaInsufficient = mediaInsufficient,
                    onBack = {},
                    onMenu = {},
                    onChat = {},
                    unread = 0,
                    menuContent = {},
                )
            }
        }
    }

    @Test
    fun `connected host with insufficient media shows checking instead of in sync`() {
        setTopBar(
            isHost = true,
            mediaInsufficient = true,
            mediaMismatch = false,
            syncErrorMs = 500L,
        )

        composeTestRule.onNodeWithText("Проверка метаданных").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Синхронно").assertCountEquals(0)
        composeTestRule.onAllNodesWithText("+500", substring = true).assertCountEquals(0)
    }

    @Test
    fun `media mismatch takes precedence over checking metadata`() {
        setTopBar(
            mediaMismatch = true,
            mediaInsufficient = true,
            syncErrorMs = 500L,
        )

        composeTestRule.onNodeWithText("Разные файлы").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Проверка метаданных").assertCountEquals(0)
        composeTestRule.onAllNodesWithText("+500", substring = true).assertCountEquals(0)
    }

    @Test
    fun `guest without fixed sync error still waits for anchor`() {
        setTopBar(
            isHost = false,
            mediaMismatch = false,
            mediaInsufficient = false,
            syncErrorMs = null,
        )

        composeTestRule.onNodeWithText("Синхронизация…").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Синхронно").assertCountEquals(0)
    }

    @Test
    fun `connected host with matched media shows in sync`() {
        setTopBar(
            isHost = true,
            mediaMismatch = false,
            mediaInsufficient = false,
            syncErrorMs = null,
        )

        composeTestRule.onNodeWithText("Синхронно").assertIsDisplayed()
    }
}
