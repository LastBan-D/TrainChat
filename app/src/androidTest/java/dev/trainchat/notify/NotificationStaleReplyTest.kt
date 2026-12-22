package dev.trainchat.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.core.app.RemoteInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.crypto.RoomId
import dev.trainchat.di.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationStaleReplyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val evidence = context.getSharedPreferences("notification-fixture", Context.MODE_PRIVATE)

    @Test
    fun capturePreviousProcess() {
        assertTrue(
            evidence.edit()
                .putString("token", AppGraph.notificationProcessToken)
                .putInt("pid", Process.myPid())
                .commit(),
        )
    }

    @Test
    fun staleRoomAndProcessActionsAreRejectedAndNewReplyStillWorks(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("replyPhase") == "verify")
        val oldToken = checkNotNull(evidence.getString("token", null))
        assertNotEquals(evidence.getInt("pid", -1), Process.myPid())
        assertNotEquals(oldToken, AppGraph.notificationProcessToken)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        try {
            val a = openRoom()
            val oldRoomAction = notificationAction(a, AppGraph.notificationProcessToken)
            val b = openRoom()
            assertNotEquals(a, b)
            send(oldRoomAction, "stale room")
            send(notificationAction(b, oldToken), "stale process")
            val missing = Intent(context, ReplyReceiver::class.java).apply {
                addReply("missing context")
            }
            context.sendBroadcast(missing)
            send(notificationAction(b, AppGraph.notificationProcessToken), "fresh reply")
            // With no peer, a valid dispatch still creates a durable outgoing chat record.
            val fresh = withTimeoutOrNull(15_000) {
                AppGraph.chat.messages.first { messages -> messages.any { it.text == "fresh reply" } }
            }
            check(fresh != null) { "A fresh notification action did not write to the active chat" }
            delay(300)
            assertTrue(AppGraph.chat.messages.value.none { it.text.startsWith("stale") || it.text == "missing context" })
            val stored = dev.trainchat.data.EncryptedMessageStore(context)
            val original = stored.loadOutcome(a) as? dev.trainchat.chat.HistoryLoad.Loaded
            assertTrue(original?.messages.orEmpty().none { it.text == "stale room" })
            val result = JSONObject()
                .put("notification_rendered", true)
                .put("stale_room_rejected", true)
                .put("stale_process_rejected", true)
                .put("missing_context_rejected", true)
                .put("valid_context_dispatched", true)
                .put("previous_pid", evidence.getInt("pid", -1))
                .put("current_pid", Process.myPid())
            instrumentation.sendStatus(
                0,
                Bundle().apply {
                    putString("trainchat_notification_stale", result.toString())
                },
            )
        } finally {
            ChatNotifier.cancel(context)
            withContext(Dispatchers.Main) { AppGraph.connection.disconnect() }
        }
    }

    private suspend fun openRoom(): String {
        withContext(Dispatchers.Main) { AppGraph.connection.startHosting(port = 0, bindHost = "127.0.0.1") }
        val payload = withTimeoutOrNull(15_000) { AppGraph.connection.pairing.first { it != null } }
        check(payload != null) { "Test room was not created" }
        val room = RoomId.of(payload)
        withContext(Dispatchers.Main) {
            AppGraph.chat.switchRoom(room)
            AppGraph.chat.activateRoom()
        }
        withTimeout(10_000) {
            while (AppGraph.chat.send("fixture ready") == null) delay(50)
        }
        return room
    }

    private fun notificationAction(room: String, token: String): PendingIntent {
        val manager = context.getSystemService(NotificationManager::class.java)
        ChatNotifier.cancel(context)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (manager.activeNotifications.any { it.id == 1001 }) {
            check(System.nanoTime() < deadline) { "Previous notification was not cleared" }
            Thread.sleep(25)
        }
        ChatNotifier.show(
            context,
            listOf(ChatMessage("fixture", "fixture", 1L, false, MessageStatus.Delivered)),
            "Peer",
            roomId = room,
            processToken = token,
        )
        repeat(40) {
            manager.activeNotifications.firstOrNull { it.id == 1001 }?.let {
                return it.notification.actions.single().actionIntent
            }
            Thread.sleep(50)
        }
        error("quick reply notification did not appear")
    }

    private fun send(action: PendingIntent, text: String) {
        action.send(context, 0, Intent().apply { addReply(text) })
    }

    private fun Intent.addReply(text: String) {
        RemoteInput.addResultsToIntent(
            arrayOf(RemoteInput.Builder(ChatNotifier.KEY_REPLY).build()),
            this,
            Bundle().apply { putCharSequence(ChatNotifier.KEY_REPLY, text) },
        )
    }
}
