package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.data.SettingsStore
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for ChatDock states, previews and offline composer gating. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ChatDockBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var repository: ChatRepository
    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    @Before
    fun setUp() {
        SettingsStore.init(ApplicationProvider.getApplicationContext<Context>())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        repository = ChatRepository(
            transport = SwitchableTransport(scope),
            scope = scope,
            expectedRoom = { "dock-room" },
        ).apply {
            start()
            runBlocking { switchRoom("dock-room") }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun render(
        messages: List<ChatMessage>,
        unread: Int = 0,
        state: ChatDockState = ChatDockState.Peek,
        connected: Boolean = true,
        onStateChange: (ChatDockState) -> Unit = {},
        onOpenFull: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                ChatDock(
                    messages = messages,
                    unread = unread,
                    state = state,
                    connected = connected,
                    onStateChange = onStateChange,
                    onOpenFull = onOpenFull,
                    repository = repository,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun msg(text: String = "Привет", image: String? = null) = ChatMessage(
        id = "m-$text-$image",
        text = text,
        sentAtMillis = 1_700_000_000_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        imageBase64 = image,
    )

    @Test
    fun `hidden dock offers open action and steps to peek`() {
        var next: ChatDockState? = null
        render(emptyList(), state = ChatDockState.Hidden, onStateChange = { next = it })
        compose.onNodeWithText(str(R.string.player_dock_open)).performClick()
        assertEquals(ChatDockState.Peek, next)
    }

    @Test
    fun `peek dock offers expand action and steps to half`() {
        var next: ChatDockState? = null
        render(emptyList(), state = ChatDockState.Peek, onStateChange = { next = it })
        compose.onNodeWithText(str(R.string.player_dock_expand)).performClick()
        assertEquals(ChatDockState.Half, next)
    }

    @Test
    fun `half dock offers more action and steps to full`() {
        var next: ChatDockState? = null
        render(emptyList(), state = ChatDockState.Half, onStateChange = { next = it })
        compose.onNodeWithText(str(R.string.common_more)).performClick()
        assertEquals(ChatDockState.Full, next)
    }

    @Test
    fun `full dock offers collapse action and steps to half`() {
        var next: ChatDockState? = null
        render(emptyList(), state = ChatDockState.Full, onStateChange = { next = it })
        compose.onNodeWithText(str(R.string.player_dock_collapse)).performClick()
        assertEquals(ChatDockState.Half, next)
    }

    @Test
    fun `dock header shows unread count and empty preview`() {
        render(emptyList(), unread = 3)
        compose.onNodeWithText(str(R.string.common_chat_unread, 3)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_no_messages)).assertIsDisplayed()
    }

    @Test
    fun `dock preview uses text content of last message`() {
        render(listOf(msg(text = "Смотри фильм")))
        compose.onNodeWithText("Смотри фильм").assertIsDisplayed()
    }

    @Test
    fun `dock preview uses photo label for captions without text`() {
        render(listOf(msg(text = "", image = "Zm9v")))
        compose.onNodeWithText(str(R.string.common_photo)).assertIsDisplayed()
    }

    @Test
    fun `dock preview uses generic message label for empty text without photo`() {
        render(listOf(msg(text = "", image = null)))
        compose.onNodeWithText(str(R.string.common_message)).assertIsDisplayed()
    }

    @Test
    fun `offline dock replaces preview with offline warning and shows offline hint`() {
        render(listOf(msg(text = "Секретное сообщение")), connected = false, state = ChatDockState.Half)
        compose.onNodeWithText(str(R.string.player_chat_offline)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.player_chat_offline_hint)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_send)).assertIsNotEnabled()
    }

    @Test
    fun `expanded dock sends typed text through the repository and opens full chat`() {
        var openedFull = false
        render(listOf(msg()), state = ChatDockState.Half, onOpenFull = { openedFull = true })
        compose.onNodeWithText(str(R.string.common_message)).performTextInput("Из дока")
        compose.onNodeWithContentDescription(str(R.string.common_send)).performClick()
        compose.waitForIdle()
        assertEquals("sent text must be stored in history", "Из дока", repository.messages.value.lastOrNull()?.text)

        compose.onNodeWithText(str(R.string.player_open_full_chat)).performClick()
        assertTrue("full chat action must propagate", openedFull)
    }
}
