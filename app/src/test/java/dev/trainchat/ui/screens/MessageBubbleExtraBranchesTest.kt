package dev.trainchat.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.ui.theme.TrainChatTheme
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Extra MessageBubble branches: photo decode/dialog, sender filtering, statuses and custom action. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
class MessageBubbleExtraBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private fun message(
        id: String = "m1",
        text: String = "Привет",
        isMine: Boolean = true,
        status: MessageStatus = MessageStatus.Read,
        senderName: String? = null,
        imageBase64: String? = null,
        reactions: Map<String, Int> = emptyMap(),
    ) = ChatMessage(
        id = id,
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
        compose.waitForIdle()
    }

    private fun photoBase64(): String {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream().use { output ->
            try {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            } finally {
                bitmap.recycle()
            }
            output.toByteArray()
        }
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    @Test
    fun `valid photo renders image opens fullscreen dialog and closes by tap`() {
        render(message(text = "Фото-подпись", imageBase64 = photoBase64()))
        val photoLabel = str(R.string.common_photo)
        compose.onNodeWithText("Фото-подпись").assertIsDisplayed()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true).assertCountEquals(1)

        compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true)[0].performClick()
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true).assertCountEquals(2)

        compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true)[1].performTouchInput { click() }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true)
                .fetchSemanticsNodes().size == 1
        }
        compose.onAllNodesWithContentDescription(photoLabel, useUnmergedTree = true).assertCountEquals(1)
    }

    @Test
    fun `invalid photo payload keeps caption and renders no image`() {
        render(message(id = "broken-photo", text = "Битая картинка", imageBase64 = "A"))
        compose.onNodeWithText("Битая картинка").assertIsDisplayed()
        compose.waitForIdle()
        compose.onAllNodesWithContentDescription(str(R.string.common_photo)).assertCountEquals(0)
    }

    @Test
    fun `incoming sender name is shown only for non blank names`() {
        val state = mutableStateOf(message(text = "Текст", isMine = false, senderName = null))
        compose.setContent {
            TrainChatTheme {
                MessageBubble(
                    message = state.value,
                    replied = null,
                    timeFormat = timeFormat,
                    onReply = {},
                    onCopy = {},
                    onEdit = null,
                    onRetry = null,
                    onReact = {},
                    onDelete = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithText("Аня").assertCountEquals(0)

        compose.runOnIdle { state.value = state.value.copy(senderName = "   ") }
        compose.waitForIdle()
        compose.onAllNodesWithText("   ").assertCountEquals(0)

        compose.runOnIdle { state.value = state.value.copy(senderName = "Аня") }
        compose.waitForIdle()
        compose.onNodeWithText("Аня").assertIsDisplayed()
    }

    @Test
    fun `outgoing status labels map to visible glyphs for every state`() {
        val state = mutableStateOf(message(status = MessageStatus.Sending))
        compose.setContent {
            TrainChatTheme {
                MessageBubble(
                    message = state.value,
                    replied = null,
                    timeFormat = timeFormat,
                    onReply = {},
                    onCopy = {},
                    onEdit = null,
                    onRetry = null,
                    onReact = {},
                    onDelete = {},
                )
            }
        }
        val expected = listOf(
            MessageStatus.Sending to "…",
            MessageStatus.Sent to "✓",
            MessageStatus.Delivered to "✓✓",
            MessageStatus.Failed to str(R.string.chat_status_not_sent),
            MessageStatus.Read to str(R.string.chat_status_read),
        )
        for ((status, label) in expected) {
            compose.runOnIdle { state.value = state.value.copy(status = status) }
            compose.waitForIdle()
            compose.onNodeWithText(label).assertIsDisplayed()
        }
    }

    @Test
    fun `custom accessibility action opens message menu`() {
        val actionsLabel = str(R.string.common_message_actions)
        render(message(text = "Действие"))
        compose.onNode(hasText("Действие") and hasClickAction())
            .performCustomAccessibilityActionWithLabel(actionsLabel)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_reply)).assertIsDisplayed()
    }

    @Test
    fun `reply menu item invokes reply callback`() {
        var replied = false
        render(message(text = "Моё сообщение"), onReply = { replied = true })
        compose.onNode(hasText("Моё сообщение") and hasClickAction()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_reply)).performClick()
        assertTrue("reply callback must run", replied)
        compose.onAllNodesWithText(str(R.string.common_reply)).assertCountEquals(0)
    }
}
