package dev.trainchat.service

import android.app.Notification
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.notify.SessionActionReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatSyncServiceTest {

    @Test
    fun `system restart without intent stops instead of claiming a live session`() {
        val controller = Robolectric.buildService(ChatSyncService::class.java).create()
        val service = controller.get()

        val result = service.onStartCommand(null, 0, 1)

        assertEquals(android.app.Service.START_NOT_STICKY, result)
        assertTrue(shadowOf(service).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun `foreground denial stops the service instead of crashing`() {
        var foregroundStarted = false
        var stoppedFor: Throwable? = null

        val started = startForegroundOrStop(
            start = {
                foregroundStarted = true
                throw SecurityException("foreground start denied")
            },
            stop = { stoppedFor = it },
        )

        assertEquals(false, started)
        assertTrue(foregroundStarted)
        assertEquals("foreground start denied", stoppedFor?.message)
    }

    @Test
    fun `connection status is reflected in foreground notification`() {
        val controller = Robolectric.buildService(ChatSyncService::class.java).create()
        val service = controller.get()
        val intent = Intent(ApplicationProvider.getApplicationContext(), ChatSyncService::class.java)
            .putExtra(ChatSyncService.EXTRA_STATUS, ConnectionStatus.Reconnecting.name)

        val result = service.onStartCommand(intent, 0, 1)

        assertEquals(android.app.Service.START_NOT_STICKY, result)
        val notification = shadowOf(service).lastForegroundNotification
        assertEquals(
            service.getString(dev.trainchat.R.string.app_name),
            notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            service.getString(dev.trainchat.R.string.service_status_reconnecting),
            notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
        val disconnect = checkNotNull(notification).actions.single().actionIntent
        assertTrue(disconnect.isImmutable)
        val broadcast = shadowOf(disconnect).savedIntent
        assertEquals(SessionActionReceiver.ACTION_DISCONNECT, broadcast.action)
        assertEquals(SessionActionReceiver::class.java.name, broadcast.component?.className)
        controller.destroy()
    }
}
