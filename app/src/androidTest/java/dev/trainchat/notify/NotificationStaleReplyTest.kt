package dev.trainchat.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Process
import androidx.core.app.RemoteInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.MainActivity
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.di.appGraph
import dev.trainchat.diag.DiagnosticsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationStaleReplyTest {
    // Держим приложение на переднем плане: иначе запрос на подтверждение
    // гостя автоматически отклоняется коллектором ProcessLifecycleOwner.
    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val evidence = context.getSharedPreferences("notification-fixture", Context.MODE_PRIVATE)
    private var guest: ConnectionManager? = null
    private var guestScope: CoroutineScope? = null

    @Test
    fun capturePreviousProcess() {
        assertTrue(
            evidence.edit()
                .putString("token", appGraph.notificationProcessToken)
                .putInt("pid", Process.myPid())
                .commit(),
        )
    }

    @Test
    fun staleRoomAndProcessActionsAreRejectedAndNewReplyStillWorks(): Unit = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("replyPhase") == "verify")
        val oldToken = checkNotNull(evidence.getString("token", null))
        assertNotEquals(evidence.getInt("pid", -1), Process.myPid())
        assertNotEquals(oldToken, appGraph.notificationProcessToken)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        try {
            awaitForeground()
            val a = openRoom()
            val oldRoomAction = notificationAction(a.room, appGraph.notificationProcessToken, a.sessionId)
            val b = openRoom(connectGuest = true)
            assertNotEquals(a.room, b.room)
            assertNotEquals(a.sessionId, b.sessionId)
            send(oldRoomAction, "stale room")
            send(notificationAction(b.room, currentReplyToken(oldToken), b.sessionId), "stale process")
            val missing = Intent(context, ReplyReceiver::class.java).apply {
                addReply("missing context")
            }
            context.sendBroadcast(missing)
            send(notificationAction(b.room, currentReplyToken(), b.sessionId), "fresh reply")
            // A valid dispatch in Connected + chat-ready state writes to the active chat.
            val fresh = withTimeoutOrNull(15_000) {
                appGraph.chat.messages.first { messages -> messages.any { it.text == "fresh reply" } }
            }
            check(fresh != null) {
                "A fresh notification action did not write to the active chat; " +
                    "status=${appGraph.connection.status.value}, " +
                    "room=${appGraph.chat.currentRoomId}, " +
                    "chatReady=${appGraph.chat.isChatReady()}, " +
                    "session=${appGraph.connection.sessionInstanceId.value}, " +
                    "notification=${ChatNotifier.currentInstance()}, " +
                    "diagnostics=${DiagnosticsLog.asText()}"
            }
            delay(300)
            assertTrue(appGraph.chat.messages.value.none { it.text.startsWith("stale") || it.text == "missing context" })
            val stored = dev.trainchat.data.EncryptedMessageStore(context)
            val original = stored.loadOutcome(a.room) as? dev.trainchat.chat.HistoryLoad.Loaded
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
            withContext(Dispatchers.Main) {
                guest?.disconnect()
                guestScope?.cancel()
                guest = null
                guestScope = null
                appGraph.connection.disconnect()
            }
        }
    }

    private data class TestRoom(val room: String, val sessionId: String)

    private fun currentReplyToken(processToken: String = appGraph.notificationProcessToken): String {
        val peer = checkNotNull(appGraph.connection.peer.value) { "Test room has no connected peer" }
        return replyToken(processToken, peer.id, peer.signingKey)
    }

    private suspend fun awaitForeground() {
        withTimeout(10_000) {
            while (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                delay(50)
            }
        }
    }

    private suspend fun openRoom(connectGuest: Boolean = false): TestRoom {
        val fixture = NotificationRoom()
        withContext(Dispatchers.Main) {
            guest?.disconnect()
            guestScope?.cancel()
            guest = null
            guestScope = null
            fixture.host()
        }
        val payload = withTimeoutOrNull(15_000) { appGraph.connection.pairing.first { it != null } }
        check(payload != null) { "Test room was not created" }
        val room = RoomId.of(payload)
        val sessionId = checkNotNull(appGraph.connection.sessionInstanceId.value) {
            "Test room has no session instance id"
        }
        withContext(Dispatchers.Main) {
            appGraph.chat.switchRoom(room)
            appGraph.chat.activateRoom()
        }
        if (connectGuest) connectLoopbackGuest(payload, fixture)
        withTimeout(10_000) {
            while (appGraph.chat.send("fixture ready") == null) delay(50)
        }
        return TestRoom(room, sessionId)
    }

    private suspend fun connectLoopbackGuest(payload: PairingPayload, fixture: NotificationRoom) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = ConnectionManager(
            context = context,
            scope = scope,
            deviceName = "Loopback guest",
            transport = SwitchableTransport(scope),
            localDeviceId = "loopback-guest",
            openLink = { fixture.guest() },
        )
        guestScope = scope
        guest = manager
        withContext(Dispatchers.Main) { manager.join(payload) }
        withTimeout(20_000) {
            while (appGraph.connection.status.value != ConnectionStatus.Connected) {
                check(manager.status.value != ConnectionStatus.Failed) {
                    "Loopback guest failed to connect: ${manager.error.value}"
                }
                val request = appGraph.connection.joinRequest.value
                if (request != null) {
                    withContext(Dispatchers.Main) { appGraph.connection.approveJoin(request, true) }
                    delay(100)
                } else {
                    delay(50)
                }
            }
        }
        withTimeout(10_000) {
            while (!appGraph.chat.isChatReady()) delay(50)
        }
    }

    private fun notificationAction(room: String, token: String, sessionId: String): PendingIntent {
        val manager = context.getSystemService(NotificationManager::class.java)
        ChatNotifier.cancel(context)
        val deadline = System.nanoTime() + 2_000_000_000L
        while (manager.activeNotifications.any { it.id == 1001 }) {
            check(System.nanoTime() < deadline) { "Previous notification was not cleared" }
            Thread.sleep(25)
        }
        // The setup send is outgoing. A reply notification needs its own incoming ID
        // so completion of the setup send cannot cancel it as an empty conversation.
        instrumentation.waitForIdleSync()
        val incoming = ChatMessage("incoming-$room", "fixture", System.currentTimeMillis(), false, MessageStatus.Delivered)
        check(
            ChatNotifier.show(
                context,
                listOf(incoming),
                "Peer",
                roomId = room,
                processToken = token,
                sessionInstanceId = sessionId,
            ),
        ) { "Notification permission or message channel unavailable" }
        repeat(100) {
            val actions = manager.activeNotifications.firstOrNull { it.id == 1001 }?.notification?.actions
            if (actions != null && actions.size == 1) {
                return actions[0].actionIntent
            }
            if (actions != null && actions.size > 1) {
                error("quick reply notification exposed ${actions.size} actions")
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
