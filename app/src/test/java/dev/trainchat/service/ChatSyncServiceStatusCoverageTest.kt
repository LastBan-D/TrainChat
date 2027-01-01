package dev.trainchat.service

import android.app.Notification
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.notify.SessionActionReceiver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Table-driven coverage of every foreground notification status branch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatSyncServiceStatusCoverageTest {

    private val expectedTexts = mapOf(
        ConnectionStatus.StartingBle to dev.trainchat.R.string.service_status_starting_ble,
        ConnectionStatus.Hosting to dev.trainchat.R.string.service_status_hosting,
        ConnectionStatus.Searching to dev.trainchat.R.string.service_status_searching,
        ConnectionStatus.Connecting to dev.trainchat.R.string.service_status_connecting,
        ConnectionStatus.Handshaking to dev.trainchat.R.string.service_status_handshaking,
        ConnectionStatus.WaitingApproval to dev.trainchat.R.string.service_status_waiting_approval,
        ConnectionStatus.Reconnecting to dev.trainchat.R.string.service_status_reconnecting,
        ConnectionStatus.Connected to dev.trainchat.R.string.service_status_connected,
        ConnectionStatus.Idle to dev.trainchat.R.string.service_status_working,
        ConnectionStatus.RoomClosed to dev.trainchat.R.string.service_status_working,
        ConnectionStatus.Failed to dev.trainchat.R.string.service_status_working,
    )

    @Test
    fun `every connection status produces the documented foreground text`() {
        for ((status, textRes) in expectedTexts) {
            val controller = Robolectric.buildService(ChatSyncService::class.java).create()
            val service = controller.get()
            val intent = Intent(ApplicationProvider.getApplicationContext(), ChatSyncService::class.java)
                .putExtra(ChatSyncService.EXTRA_STATUS, status.name)
                .putExtra(SessionActionReceiver.EXTRA_SESSION_ID, "session-$status")

            val result = service.onStartCommand(intent, 0, 1)

            assertEquals("$status must return START_NOT_STICKY", android.app.Service.START_NOT_STICKY, result)
            val notification = shadowOf(service).lastForegroundNotification
            assertNotNull("$status must show a foreground notification", notification)
            assertEquals(
                "$status notification text",
                service.getString(textRes),
                notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
            assertEquals("$status disconnect action", 1, notification?.actions?.size)
            val disconnectIntent = shadowOf(notification!!.actions.single().actionIntent).savedIntent
            assertEquals("session-$status", disconnectIntent.data?.lastPathSegment)
            assertEquals("session-$status", disconnectIntent.getStringExtra(SessionActionReceiver.EXTRA_SESSION_ID))
            controller.destroy()
        }
    }

    @Test
    fun `unknown or missing status falls back to generic working text with unknown session path`() {
        for (statusName in listOf(null, "NOT_A_STATUS")) {
            val controller = Robolectric.buildService(ChatSyncService::class.java).create()
            val service = controller.get()
            val intent = Intent(ApplicationProvider.getApplicationContext(), ChatSyncService::class.java)
            if (statusName != null) intent.putExtra(ChatSyncService.EXTRA_STATUS, statusName)

            service.onStartCommand(intent, 0, 1)

            val notification = shadowOf(service).lastForegroundNotification
            assertNotNull(notification)
            assertEquals(
                "fallback notification text for $statusName",
                service.getString(dev.trainchat.R.string.service_status_working),
                notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
            assertEquals("disconnect action must be present", 1, notification?.actions?.size)
            assertEquals(
                "missing session id must fall back to unknown path",
                "unknown",
                shadowOf(notification!!.actions.single().actionIntent).savedIntent.data?.lastPathSegment,
            )
            controller.destroy()
        }
    }

    @Test
    fun `startForegroundOrStop reports success when foreground start succeeds`() {
        var called = false
        assertTrue(startForegroundOrStop(start = { called = true }, stop = { error("must not stop") }))
        assertTrue(called)
    }

    @Test
    @Config(sdk = [33])
    fun `Android 13 starts the foreground service without a foreground type`() {
        val controller = Robolectric.buildService(ChatSyncService::class.java).create()
        val service = controller.get()
        val intent = Intent(ApplicationProvider.getApplicationContext(), ChatSyncService::class.java)
            .putExtra(ChatSyncService.EXTRA_STATUS, ConnectionStatus.Connected.name)

        assertEquals(
            android.app.Service.START_NOT_STICKY,
            service.onStartCommand(intent, 0, 1),
        )
        assertNotNull(shadowOf(service).lastForegroundNotification)
        controller.destroy()
    }

    @Test
    fun `blank session ids use the unknown disconnect path`() {
        for (sessionId in listOf("", "   ")) {
            val controller = Robolectric.buildService(ChatSyncService::class.java).create()
            val service = controller.get()
            val intent = Intent(ApplicationProvider.getApplicationContext(), ChatSyncService::class.java)
                .putExtra(ChatSyncService.EXTRA_STATUS, ConnectionStatus.Connected.name)
                .putExtra(SessionActionReceiver.EXTRA_SESSION_ID, sessionId)

            service.onStartCommand(intent, 0, 1)

            val notification = checkNotNull(shadowOf(service).lastForegroundNotification)
            val disconnect = notification.actions.single().actionIntent
            assertEquals("unknown", shadowOf(disconnect).savedIntent.data?.lastPathSegment)
            controller.destroy()
        }
    }

    @Test
    fun `binding is unsupported and returns null`() {
        val controller = Robolectric.buildService(ChatSyncService::class.java).create()
        assertEquals(null, controller.get().onBind(null))
        controller.destroy()
    }

    @Test
    fun `radio probes can stop before promotion while established rooms request foreground startup`() {
        val calls = mutableListOf<String>()
        val context = object : android.content.ContextWrapper(ApplicationProvider.getApplicationContext()) {
            override fun startService(service: Intent): android.content.ComponentName? {
                calls += "probe"
                return service.component
            }

            override fun startForegroundService(service: Intent): android.content.ComponentName? {
                calls += "foreground"
                return service.component
            }
        }
        ChatSyncService.start(context, ConnectionStatus.StartingBle)
        ChatSyncService.start(context, ConnectionStatus.Searching)
        ChatSyncService.start(context, ConnectionStatus.Hosting)
        ChatSyncService.start(context, ConnectionStatus.Connected)
        assertEquals(listOf("probe", "probe", "foreground", "foreground"), calls)
    }

    @Test
    fun `start and stop helpers target the foreground service`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()

        ChatSyncService.start(context, ConnectionStatus.Connected, "session-coverage")
        val start = shadowOf(context as android.app.Application).nextStartedService
        assertEquals(ChatSyncService::class.java.name, start?.component?.className)
        assertEquals(ConnectionStatus.Connected.name, start?.getStringExtra(ChatSyncService.EXTRA_STATUS))
        assertEquals("session-coverage", start?.getStringExtra(SessionActionReceiver.EXTRA_SESSION_ID))

        ChatSyncService.start(context, ConnectionStatus.Connected)
        assertEquals(
            ChatSyncService::class.java.name,
            shadowOf(context).nextStartedService?.component?.className,
        )

        ChatSyncService.stop(context)
        assertEquals(ChatSyncService::class.java.name, shadowOf(context).nextStoppedService?.component?.className)
    }
}
