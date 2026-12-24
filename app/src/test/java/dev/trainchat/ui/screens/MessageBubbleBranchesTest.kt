package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.ui.theme.TrainChatTheme
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for the message bubble: statuses, quote, reactions, menu and delete flow. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class MessageBubbleBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private fun str(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    private fun message(
        text: String = "Привет",
        isMine: Boolean = true,
        status: MessageStatus = MessageStatus.Read,
        senderName: String? = null,
        imageBase64: String? = null,
        reactions: Map<String, Int> = emptyMap(),
    ) = ChatMessage(
        id = "m1",
        text = text,
        sentAtMillis = 1_700_000_000_000L,
        isMine = isMine,
        status = status,
        senderName = senderName,
        imageBase64 = imageBase64,
        reactions = reactions,
    )

    private fun render(
        message: ChatMessage = message(),
        replied: ChatMessage? = null,
        onReply: () -> Unit = {},
        onCopy: () -> Unit = {},
        onEdit: (() -> Unit)? = null,
        onRetry: (() -> Unit)? = null,
        onReact: (String) -> Unit = {},
        onDelete: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                MessageBubble(
                    message = message,
                    replied = replied,
                    timeFormat = timeFormat,
                    onReply = onReply,
                    onCopy = onCopy,
                    onEdit = onEdit,
                    onRetry = onRetry,
                    onReact = onReact,
                    onDelete = onDelete,
                )
            }
        }
    }

    private fun openMenu(text: String = "Привет") {
        compose.onNode(hasText(text) and hasClickAction()).performClick()
        compose.waitForIdle()
    }

    private fun stateDescriptionOf(text: String = "Привет"): String? {
        val node = compose.onNode(hasText(text)).fetchSemanticsNode()
        return if (node.config.contains(SemanticsProperties.StateDescription)) {
            node.config[SemanticsProperties.StateDescription]
        } else {
            null
        }
    }

    @Test
    fun `outgoing messages show their status label`() {
        render(message(status = MessageStatus.Failed))
        compose.onNodeWithText(str(R.string.chat_status_not_sent)).assertIsDisplayed()
    }

    @Test
    fun `each outgoing status maps to its documented accessibility state description`() {
        val status = androidx.compose.runtime.mutableStateOf(MessageStatus.Sending)
        compose.setContent {
            TrainChatTheme {
                MessageBubble(
                    message = message(status = status.value),
                    replied = null,
                    timeFormat = timeFormat,
                    onReply = {}, onCopy = {}, onEdit = {}, onRetry = {}, onReact = {}, onDelete = {},
                )
            }
        }
        val expected = mapOf(
            MessageStatus.Sending to str(R.string.chat_state_sending),
            MessageStatus.Failed to str(R.string.chat_state_failed),
            MessageStatus.Sent to str(R.string.chat_state_sent),
            MessageStatus.Delivered to str(R.string.chat_state_delivered),
            MessageStatus.Read to str(R.string.chat_state_read),
        )
        for ((value, state) in expected) {
            compose.runOnIdle { status.value = value }
            compose.waitForIdle()
            assertEquals("$value accessibility state", state, stateDescriptionOf())
        }
    }

    @Test
    fun `incoming message shows sender and has no outgoing status label`() {
        render(message(isMine = false, status = MessageStatus.Sent, senderName = "Аня"))
        compose.onNodeWithText("Аня").assertIsDisplayed()
        compose.onAllNodesWithText("✓").assertCountEquals(0)
        assertEquals("incoming message has no outgoing state description", null, stateDescriptionOf())
    }

    @Test
    fun `reply quote distinguishes peer messages and blank photo captions`() {
        render(
            message(text = "Согласен"),
            replied = message(text = "", isMine = false, senderName = null, imageBase64 = "Zm9v"),
        )
        compose.onNodeWithText(str(R.string.common_peer)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_photo)).assertIsDisplayed()
    }

    @Test
    fun `reply quote falls back to generic message for blank text without photo`() {
        render(
            message(text = "Согласен"),
            replied = message(text = "", isMine = false, senderName = null),
        )
        compose.onNodeWithText(str(R.string.common_peer)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_message)).assertIsDisplayed()
    }

    @Test
    fun `reply quote distinguishes own messages`() {
        render(message(text = "Ответ"), replied = message(text = "Первое", isMine = true))
        compose.onNodeWithText(str(R.string.chat_reply_you)).assertIsDisplayed()
        compose.onNodeWithText("Первое").assertIsDisplayed()
    }

    @Test
    fun `reactions are displayed with counts`() {
        render(message(reactions = mapOf("👍" to 2, "❤️" to 1)))
        compose.onNodeWithText("👍 2").assertIsDisplayed()
        compose.onNodeWithText("❤️ 1").assertIsDisplayed()
    }

    @Test
    fun `menu exposes copy edit retry reactions and delete for own text message`() {
        var copied = false
        var edited = false
        var retried = false
        var reacted: String? = null
        var deleted = false
        render(
            onCopy = { copied = true },
            onEdit = { edited = true },
            onRetry = { retried = true },
            onReact = { reacted = it },
            onDelete = { deleted = true },
        )
        openMenu()
        compose.onNodeWithText(str(R.string.common_copy)).performClick()
        assertTrue("copy must invoke callback", copied)

        openMenu()
        compose.onNodeWithText(str(R.string.common_edit)).performClick()
        assertTrue("edit must invoke callback", edited)

        openMenu()
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        assertTrue("retry must invoke callback", retried)

        openMenu()
        compose.onNodeWithText("😂").performClick()
        assertEquals("😂", reacted)

        openMenu()
        compose.onNodeWithText(str(R.string.common_delete)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_confirm_delete_message_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.common_confirm_delete_message_title)).assertCountEquals(0)
        assertEquals("cancel must not delete", false, deleted)

        openMenu()
        compose.onNodeWithText(str(R.string.common_delete)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_confirm_delete_message_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_delete)).performClick()
        compose.waitForIdle()
        assertTrue("confirm must delete", deleted)
    }

    @Test
    fun `menu omits copy for empty text and omits edit retry when callbacks are null`() {
        render(message(text = ""), onEdit = null, onRetry = null)
        compose.onNode(hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_reply)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_copy)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.common_edit)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.common_retry)).assertCountEquals(0)
    }
}
