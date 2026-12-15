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
        ChatNotifier.show(context, listOf(message("hello", mine = false)), "Гость")

        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals(NotificationChannels.MESSAGES, notification.channelId)
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals(1, notification.actions.size)
        assertEquals(context.getString(dev.trainchat.R.string.common_reply), notification.actions.single().title)
        assertNotNull(notification.actions.single().remoteInputs?.singleOrNull())
    }

    @Test
    fun `hidden notification text does not include message body`() {
        ChatNotifier.show(context, listOf(message("secret body", mine = false)), "Гость")

        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals("Гость", notification.extras.getCharSequence(NotificationCompat.EXTRA_TITLE))
        assertEquals(
            context.getString(dev.trainchat.R.string.notification_new_message),
            notification.extras.getCharSequence(NotificationCompat.EXTRA_TEXT),
        )
        assertFalse(notification.extras.toString().contains("secret body"))
    }

    @Test
    fun `cancel removes the notification`() {
        ChatNotifier.show(context, listOf(message("hello", mine = false)), "Гость")
        ChatNotifier.cancel(context)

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
