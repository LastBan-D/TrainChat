package dev.trainchat.notify

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SessionActionReceiverTest {
    @Test
    fun `only disconnect action forwards the session`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fields = NotificationActionGateway::class.java.declaredFields.filter {
            it.name == "replyHandler" || it.name == "disconnectHandler"
        }
        val originals = fields.associateWith { field ->
            field.isAccessible = true
            field.get(null)
        }
        try {
            val calls = mutableListOf<String?>()
            NotificationActionGateway.register(
                reply = { _, _, _, _, complete -> complete(false) },
                disconnect = { calls.add(it) },
            )
            val receiver = SessionActionReceiver()
            receiver.onReceive(context, Intent("unrelated"))
            assertEquals(emptyList<String?>(), calls)
            receiver.onReceive(
                context,
                Intent(SessionActionReceiver.ACTION_DISCONNECT)
                    .putExtra(SessionActionReceiver.EXTRA_SESSION_ID, "room-session"),
            )
            assertEquals(listOf("room-session"), calls)
        } finally {
            originals.forEach { (field, value) -> field.set(null, value) }
        }
    }
}
