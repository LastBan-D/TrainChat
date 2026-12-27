package dev.trainchat.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.data.SettingsStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Covers ChatNotifier privacy, preview, reply-action and stale-cancel branches. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ChatNotifierBranchesTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(NotificationManager::class.java)!!

    @Before
    fun setUp() {
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        SettingsStore.showTextInNotifications = true
        ChatNotifier.cancel(context)
    }

    @After
    fun tearDown() {
        ChatNotifier.cancel(context)
        SettingsStore.showTextInNotifications = false
    }

    private fun msg(
        id: String,
        text: String = "Привет",
        isMine: Boolean = false,
        image: String? = null,
        isSystem: Boolean = false,
    ) = ChatMessage(
        id = id,
        text = text,
        sentAtMillis = 1_700_000_000_000L,
        isMine = isMine,
        status = MessageStatus.Delivered,
        imageBase64 = image,
        isSystem = isSystem,
    )

    @Suppress("DEPRECATION")
    private fun messageBodies(notification: Notification): List<String> {
        val extras = notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        return extras.orEmpty().map { (it as Bundle).getCharSequence("text").toString() }
    }

    @Test
    fun `show text mode uses private messaging style with reply action and photo fallback`() {
        SettingsStore.showTextInNotifications = true
        ChatNotifier.show(
            context = context,
            messages = listOf(
                msg("s1", isMine = true),
                msg("s2", isSystem = true),
                msg("p1", text = "", image = "Zm9v"),
                msg("p2", text = "", image = null),
                msg("p3", text = "Привет"),
            ),
            peerName = "Аня",
            roomId = "room-1",
            processToken = "proc-1",
            sessionInstanceId = "session-1",
        )
        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals(1, notification.actions?.size)
        assertEquals(
            listOf(
                "Привет",
                context.getString(R.string.notification_photo_preview),
                context.getString(R.string.common_message),
                "Привет",
            ),
            messageBodies(notification),
        )
        assertEquals(ChatNotifier.Instance("session-1", "p3"), ChatNotifier.currentInstance())

        ChatNotifier.show(
            context = context,
            messages = listOf(msg("p1", text = "", image = "Zm9v")),
            peerName = "Аня",
            roomId = null,
            processToken = "proc-1",
            sessionInstanceId = null,
        )
        assertEquals(0, shadowOf(manager).getAllNotifications().single().actions?.size ?: 0)
        assertEquals(ChatNotifier.Instance(null, "p1"), ChatNotifier.currentInstance())

        ChatNotifier.show(
            context = context,
            messages = listOf(msg("p1", text = "", image = "Zm9v")),
            peerName = "Аня",
            roomId = "room-1",
            processToken = "proc-1",
            sessionInstanceId = "  ",
        )
        assertEquals(0, shadowOf(manager).getAllNotifications().single().actions?.size ?: 0)
        assertEquals(ChatNotifier.Instance("  ", "p1"), ChatNotifier.currentInstance())
    }

    @Test
    fun `hidden text mode redacts body but keeps private visibility and reply action`() {
        SettingsStore.showTextInNotifications = false
        ChatNotifier.show(
            context = context,
            messages = listOf(msg("p1", text = "Секретный текст")),
            peerName = "Аня",
            roomId = "room-1",
            processToken = "proc-1",
            sessionInstanceId = "session-1",
        )
        val notification = shadowOf(manager).getAllNotifications().single()
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals("Аня", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            context.getString(R.string.notification_new_message),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString(),
        )
        assertFalse(notification.extras.toString().contains("Секретный текст"))
        assertEquals(1, notification.actions?.size)
    }

    @Test
    fun `cancelIfCurrent only cancels the still shown instance`() {
        SettingsStore.showTextInNotifications = true
        ChatNotifier.show(context, listOf(msg("p1")), "Аня", "room-1", "proc-1", "session-1")
        val shown = checkNotNull(ChatNotifier.currentInstance())

        ChatNotifier.cancelIfCurrent(context, ChatNotifier.Instance("session-1", "older"))
        assertEquals("stale instance must not cancel current notification", shown, ChatNotifier.currentInstance())
        assertEquals(1, shadowOf(manager).getAllNotifications().size)

        ChatNotifier.cancelIfCurrent(context, shown)
        assertNull("matching instance must clear shown state", ChatNotifier.currentInstance())
        assertEquals(0, shadowOf(manager).getAllNotifications().size)

        ChatNotifier.cancelIfCurrent(context, null)
    }

    @Test
    fun groupMessagesUseNamedSenderAndFallbackForBlankNames() {
        val messages = listOf(msg("a").copy(senderName = "Alice"), msg("b").copy(senderName = "  "))
        assertEquals(true, ChatNotifier.show(context, messages, "Peer", "room", "process", "session"))
        val notification = shadowOf(manager).getAllNotifications().single()
        val style = androidx.core.app.NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notification)!!
        assertEquals(listOf("Alice", "Peer"), style.messages.map { it.person?.name.toString() })
        assertEquals("b", ChatNotifier.currentInstance()?.latestMessageId)
    }

    @Test
    fun outgoingAndSystemOnlyMessagesDoNotSetIncomingId() {
        val messages = listOf(msg("a", isMine = true), msg("b", isSystem = true))
        assertEquals(true, ChatNotifier.show(context, messages, "Peer", "room", "process"))
        assertNull(ChatNotifier.currentInstance()!!.latestMessageId)
    }

    @Test
    fun disabledNotificationsLeaveNoInstance() {
        shadowOf(manager).setNotificationsEnabled(false)
        try {
            assertFalse(ChatNotifier.show(context, listOf(msg("a")), "Peer", "room", "process"))
            assertNull(ChatNotifier.currentInstance())
        } finally {
            shadowOf(manager).setNotificationsEnabled(true)
        }
    }
}
