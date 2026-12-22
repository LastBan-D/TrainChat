package dev.trainchat.notify

import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationReplyPolicyTest {
    @Test
    fun `process token and room context must exactly match active values`() {
        assertTrue(NotificationReplyContext.isCurrentProcess("process", "process"))
        assertFalse(NotificationReplyContext.isCurrentProcess("old", "process"))
        assertFalse(NotificationReplyContext.isCurrentProcess(null, "process"))
        assertFalse(NotificationReplyContext.isCurrentProcess("", "process"))
        assertTrue(NotificationReplyContext.matchesRoom("room-a", "room-a"))
        assertFalse(NotificationReplyContext.matchesRoom("room-a", "room-b"))
        assertFalse(NotificationReplyContext.matchesRoom(null, "room-a"))
        assertFalse(NotificationReplyContext.matchesRoom("", "room-a"))
    }

    @Test
    fun `receiver ignores replies missing room or process token`() {
        val missingRoom = Intent(ChatNotifier.ACTION_REPLY).apply {
            putExtra(ChatNotifier.EXTRA_PROCESS_TOKEN, "process")
            addReply("hello")
        }
        val missingToken = Intent(ChatNotifier.ACTION_REPLY).apply {
            putExtra(ChatNotifier.EXTRA_ROOM_ID, "room-a")
            addReply("hello")
        }
        val valid = Intent(ChatNotifier.ACTION_REPLY).apply {
            putExtra(ChatNotifier.EXTRA_ROOM_ID, "room-a")
            putExtra(ChatNotifier.EXTRA_PROCESS_TOKEN, "process")
            addReply("hello")
        }
        assertEquals(null, notificationReplyTarget(missingRoom))
        assertEquals(null, notificationReplyTarget(missingToken))
        assertEquals(NotificationReplyTarget("room-a", "process"), notificationReplyTarget(valid))
    }

    private fun Intent.addReply(text: String) {
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(ChatNotifier.KEY_REPLY).build()),
            this,
            Bundle().apply { putCharSequence(ChatNotifier.KEY_REPLY, text) },
        )
    }
}
