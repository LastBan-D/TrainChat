package dev.trainchat.notify

import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatNotifierTest {
    private lateinit var context: Context
    private lateinit var manager: NotificationManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        manager = context.getSystemService(NotificationManager::class.java)
        NotificationChannels.create(context)
    }

    @Test
    fun `message notification is private and has a remote reply action`() {
        ChatNotifier.show(
            context,
            listOf(message("hello", mine = false)),
            "Гость",
            roomId = "room-1",
            processToken = "process-1",
            sessionInstanceId = "session-1",
        )

        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals(NotificationChannels.MESSAGES, notification.channelId)
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals(1, notification.actions.size)
        assertEquals(context.getString(dev.trainchat.R.string.common_reply), notification.actions.single().title)
        assertNotNull(notification.actions.single().remoteInputs?.singleOrNull())
        assertEquals(
            "room-1",
            shadowOf(notification.actions.single().actionIntent).savedIntent.getStringExtra(ChatNotifier.EXTRA_ROOM_ID),
        )
        assertEquals(
            "process-1",
            shadowOf(notification.actions.single().actionIntent).savedIntent.getStringExtra(ChatNotifier.EXTRA_PROCESS_TOKEN),
        )
        assertEquals(
            "session-1",
            shadowOf(notification.actions.single().actionIntent).savedIntent.getStringExtra(ChatNotifier.EXTRA_SESSION_ID),
        )
    }

    @Test
    fun `notification without room has no quick reply action`() {
        ChatNotifier.show(context, listOf(message("hello", mine = false)), "Гость", roomId = null, processToken = "process-1")

        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals(0, notification.actions?.size ?: 0)
    }

    @Test
    fun `hidden notification text does not include message body`() {
        ChatNotifier.show(context, listOf(message("secret body", mine = false)), "Гость", roomId = "room-1", processToken = "process-1")

        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals("Гость", notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE))
        assertEquals(
            context.getString(dev.trainchat.R.string.notification_new_message),
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
        assertFalse(notification.extras.toString().contains("secret body"))
    }

    @Test
    fun `turning off previews removes existing messaging style and extras`() {
        dev.trainchat.data.SettingsStore.init(context)
        ChatNotifier.setPreviewEnabled(context, true)
        val rows = listOf(message("secret body", mine = false))
        ChatNotifier.show(context, rows, "Guest", roomId = "room", processToken = "token")
        val shown = shadowOf(manager).getAllNotifications().single()
        assertNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown))
        ChatNotifier.setPreviewEnabled(context, false)
        assertTrue(shadowOf(manager).getAllNotifications().isEmpty())
        ChatNotifier.show(context, rows, "Guest", roomId = "room", processToken = "token")
        val hidden = shadowOf(manager).getAllNotifications().single()
        assertFalse(hidden.extras.toString().contains("secret body"))
        assertEquals(null, NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(hidden))
    }

    @Test
    fun `cancel removes the notification`() {
        ChatNotifier.show(context, listOf(message("hello", mine = false)), "Гость", roomId = "room-1", processToken = "process-1")
        ChatNotifier.cancel(context)

        assertTrue(shadowOf(manager).getAllNotifications().isEmpty())
    }

    @Test
    fun `quick reply completion does not cancel a newer notification`() {
        val first = message("first", mine = false)
        val second = message("second", mine = false)
        ChatNotifier.show(
            context,
            listOf(first),
            "Гость",
            roomId = "room-1",
            processToken = "process-1",
            sessionInstanceId = "session-1",
        )
        val captured = ChatNotifier.currentInstance()
        ChatNotifier.show(
            context,
            listOf(first, second),
            "Гость",
            roomId = "room-1",
            processToken = "process-1",
            sessionInstanceId = "session-1",
        )

        ChatNotifier.cancelIfCurrent(context, captured)
        assertEquals(1, shadowOf(manager).getAllNotifications().size)

        ChatNotifier.cancelIfCurrent(context, ChatNotifier.currentInstance())
        assertTrue(shadowOf(manager).getAllNotifications().isEmpty())
    }

    private fun message(text: String, mine: Boolean) = ChatMessage(
        id = "id-$text",
        text = text,
        sentAtMillis = 1L,
        isMine = mine,
        status = MessageStatus.Sent,
    )
}
