package dev.trainchat.notify

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.data.SettingsStore
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Branch coverage for notification reply parsing, dispatch and receiver entry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ReplyReceiverBranchCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(android.app.NotificationManager::class.java)!!

    @Before
    fun setUp() {
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        NotificationChannels.create(context)
        ChatNotifier.cancel(context)
        NotificationActionGateway.register(
            reply = { _, _, _, _, result -> result(false) },
            disconnect = {},
        )
    }

    @After
    fun tearDown() {
        ChatNotifier.cancel(context)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10_000))
    }

    private fun targetIntent(
        room: String? = "room-1",
        token: String? = "token-1",
        session: String? = "sess-1",
    ) = Intent(ChatNotifier.ACTION_REPLY).apply {
        room?.let { putExtra(ChatNotifier.EXTRA_ROOM_ID, it) }
        token?.let { putExtra(ChatNotifier.EXTRA_PROCESS_TOKEN, it) }
        session?.let { putExtra(ChatNotifier.EXTRA_SESSION_ID, it) }
    }

    private fun Intent.withReply(text: String, key: String = ChatNotifier.KEY_REPLY): Intent = apply {
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(key).build()),
            this,
            Bundle().apply { putCharSequence(key, text) },
        )
    }

    private fun incomingMessage() = ChatMessage(
        id = "msg-1",
        text = "Привет",
        sentAtMillis = 1_700_000_000_000L,
        isMine = false,
        status = MessageStatus.Delivered,
    )

    private fun showNotification() {
        ChatNotifier.show(
            context = context,
            messages = listOf(incomingMessage()),
            peerName = "Аня",
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = "sess-1",
        )
    }

    @Test
    fun `reply target rejects blank extras and returns complete target`() {
        assertNull(notificationReplyTarget(Intent(ChatNotifier.ACTION_REPLY)))
        assertNull(notificationReplyTarget(targetIntent(room = "  ")))
        assertNull(notificationReplyTarget(targetIntent(token = " ")))
        assertNull(notificationReplyTarget(targetIntent(session = "")))
        assertEquals(
            NotificationReplyTarget("room-1", "token-1", "sess-1"),
            notificationReplyTarget(targetIntent()),
        )
    }

    @Test
    fun `reply text rejects missing results unknown key and blank text`() {
        assertNull(notificationReplyText(Intent(ChatNotifier.ACTION_REPLY)))
        assertNull(notificationReplyText(targetIntent().withReply("hello", key = "other-key")))
        assertNull(notificationReplyText(targetIntent().withReply("   ")))
        assertEquals("hello", notificationReplyText(targetIntent().withReply("  hello  ")))
    }

    @Test
    fun `dispatch cancels current notification only on successful delivery`() {
        showNotification()
        val shown = checkNotNull(ChatNotifier.currentInstance())
        var finished = 0

        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = "sess-1",
            text = "привет",
            send = { _, _, _, text, result ->
                assertEquals("привет", text)
                result(true)
            },
            finish = { finished++ },
        )

        assertEquals(1, finished)
        assertNull("delivered reply must cancel the shown notification", ChatNotifier.currentInstance())
        assertTrue(shown.isNotificationAbsent())

        showNotification()
        var failedFinished = 0
        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = "sess-1",
            text = "привет",
            send = { _, _, _, _, result -> result(false) },
            finish = { failedFinished++ },
        )
        assertEquals(1, failedFinished)
        assertNotNull("failed reply must keep the notification", ChatNotifier.currentInstance())
        assertEquals(1, shadowOf(manager).getAllNotifications().size)
    }

    @Test
    fun `reply action from an older message preserves the current notification`() {
        showNotification()
        val current = checkNotNull(ChatNotifier.currentInstance())
        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = current.sessionInstanceId,
            text = "hello",
            notificationInstance = current.copy(latestMessageId = "older-message"),
            send = { _, _, _, _, result -> result(true) },
            finish = {},
        )
        assertEquals(current, ChatNotifier.currentInstance())
        assertEquals(1, shadowOf(manager).getAllNotifications().size)
    }

    @Test
    fun `reply started without a tracked notification preserves a newly shown message`() {
        assertNull(ChatNotifier.currentInstance())
        var finished = 0
        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = "sess-1",
            text = "hello",
            send = { _, _, _, _, result ->
                showNotification()
                result(true)
            },
            finish = { finished++ },
        )
        assertEquals(1, finished)
        assertNotNull(ChatNotifier.currentInstance())
        assertEquals(1, shadowOf(manager).getAllNotifications().size)
    }

    @Test
    fun `dispatch cancels any notification when no instance was tracked and finishes on throw`() {
        showNotification()
        val previous = shadowOf(manager).getAllNotifications().single()
        val id = manager.activeNotifications.single().id
        ChatNotifier.cancel(context)
        manager.notify(id, previous)
        assertEquals(1, shadowOf(manager).getAllNotifications().size)
        assertNull(ChatNotifier.currentInstance())
        var finished = 0
        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = "sess-1",
            text = "hello",
            send = { _, _, _, _, result -> result(true) },
            finish = { finished++ },
        )
        assertEquals(1, finished)
        assertTrue(shadowOf(manager).getAllNotifications().isEmpty())

        showNotification()
        var throwFinished = 0
        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "token-1",
            sessionInstanceId = "sess-1",
            text = "hello",
            send = { _, _, _, _, _ -> throw IllegalStateException("send failed") },
            finish = { throwFinished++ },
        )
        assertEquals(1, throwFinished)
        assertNotNull("thrown dispatch must not cancel the notification", ChatNotifier.currentInstance())
    }

    @Test
    fun `receiver ignores incomplete intents and dispatches valid reply`() {
        val received = mutableListOf<List<String?>>()
        NotificationActionGateway.register(
            reply = { roomId, token, sessionId, text, result ->
                received += listOf(roomId, token, sessionId, text)
                result(true)
            },
            disconnect = {},
        )
        val receiver = ReplyReceiver()

        receiver.onReceive(context, Intent(ChatNotifier.ACTION_REPLY))
        receiver.onReceive(context, targetIntent())
        val valid = targetIntent().withReply("  ответ  ")
        receiver.onReceive(context, valid)

        assertEquals(
            listOf(listOf("room-1", "token-1", "sess-1", "ответ")),
            received,
        )
    }

    private fun ChatNotifier.Instance.isNotificationAbsent(): Boolean = shadowOf(manager).getAllNotifications().none { notification ->
        notification.extras.getCharSequence("android.title")?.toString() == "Аня"
    }
}
