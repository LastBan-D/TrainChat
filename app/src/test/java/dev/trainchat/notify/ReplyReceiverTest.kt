package dev.trainchat.notify

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReplyReceiverTest {
    @Test
    fun `reply extraction trims input and rejects blank text`() {
        assertEquals("hello", notificationReplyText(replyIntent("  hello  ")))
        assertEquals(null, notificationReplyText(replyIntent("   ")))
    }

    @Test
    fun `reply dispatch cancels notification only after delivery and finishes`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var sent: String? = null
        var result: ((Boolean) -> Unit)? = null
        var finished = false

        dispatchNotificationReply(
            context = context,
            roomId = "room-1",
            processToken = "process-1",
            sessionInstanceId = "session-1",
            text = "hello",
            send = { _, _, _, text, callback ->
                sent = text
                result = callback
            },
            finish = { finished = true },
        )

        assertEquals("hello", sent)
        assertEquals(false, finished)
        result?.invoke(true)
        assertTrue(finished)
    }

    @Test
    fun `failed reply keeps the message notification visible`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var callback: ((Boolean) -> Unit)? = null
        var finished = false
        NotificationChannels.create(context)
        ChatNotifier.show(
            context,
            emptyList(),
            "Гость",
            roomId = "room-1",
            processToken = "process-1",
            sessionInstanceId = "session-1",
        )
        dispatchNotificationReply(
            context,
            "room-1",
            "process-1",
            "session-1",
            "retry me",
            { _, _, _, _, result -> callback = result },
        ) {
            finished = true
        }

        callback?.invoke(false)

        val active = context.getSystemService(android.app.NotificationManager::class.java)
            .activeNotifications
        assertTrue(active.any { it.id == 1001 })
        assertTrue(finished)
    }

    private fun replyIntent(text: String): Intent = Intent(ChatNotifier.ACTION_REPLY).also { intent ->
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(ChatNotifier.KEY_REPLY).build()),
            intent,
            Bundle().apply { putCharSequence(ChatNotifier.KEY_REPLY, text) },
        )
    }
}
