package dev.trainchat.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.RoomHistoryCipher
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.mediaLibraryStore
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Behavioral branch coverage for the appGraph composition root. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class AppGraphBranchCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val main = StandardTestDispatcher()
    private val cipher = ToggleCipher()
    private var keyStoreProvider: java.security.Provider? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        keyStoreProvider = dev.trainchat.data.AndroidKeyStoreCiphersCoverageTest.FakeAndroidKeyStoreProvider()
        java.security.Security.insertProviderAt(keyStoreProvider, 1)
        dev.trainchat.data.AndroidKeyStoreCiphersCoverageTest.FakeAndroidKeyStore.entries.clear()
        dev.trainchat.data.AndroidKeyStoreHistoryFileCipher.resetKey()
        dev.trainchat.data.AndroidKeyStoreCipher.resetKey()
        appGraph.resetForTests()
        DiagnosticsLog.clear()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        java.io.File(context.filesDir, "chat-history").deleteRecursively()
        java.io.File(context.filesDir, "history.enc").delete()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)
        MovieSelectionStore.clear()
        java.io.File(context.filesDir, "room_history.enc").delete()
        RoomHistoryRepository.resetForTests(cipher)
        cipher.failEncrypt = false
        cipher.failDecrypt = false
    }

    @After
    fun tearDown() {
        appGraph.resetForTests()
        mediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        RoomHistoryRepository.resetForTests(cipher)
        java.io.File(context.filesDir, "room_history.enc").delete()
        java.io.File(context.filesDir, "chat-history").deleteRecursively()
        java.io.File(context.filesDir, "history.enc").delete()
        keyStoreProvider?.let { java.security.Security.removeProvider(it.name) }
        keyStoreProvider = null
        drain()
        Dispatchers.resetMain()
    }

    private fun drain() = main.scheduler.runCurrent()

    private fun awaitUntil(condition: () -> Boolean) = kotlinx.coroutines.runBlocking {
        // Hosted CI runs two test JVMs on a shared runner; startup/network
        // loops can need more than a few seconds of wall-clock time.
        kotlinx.coroutines.withTimeout(20_000) {
            while (true) {
                drain()
                if (condition()) break
                kotlinx.coroutines.delay(10)
            }
        }
    }

    private fun switchRoom(roomId: String) {
        val change = CoroutineScope(main).async { appGraph.chat.switchRoom(roomId) }
        awaitUntil { change.isCompleted }
        change.getCompleted()
    }

    private fun payload(pskByte: Int = 7, withWifi: Boolean = false) = PairingPayload(
        port = 59998,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { pskByte.toByte() }),
        displayName = "Зал",
        wifiSsid = if (withWifi) "TrainChat" else null,
        wifiPassword = if (withWifi) "secret1234" else null,
        hostAddress = "127.0.0.1",
    )

    /** Starts a guest attempt that fails fast over loopback and then waits in a test-scheduler delay. */
    private fun joinGuest(p: PairingPayload) {
        appGraph.connection.join(p)
        awaitUntil {
            appGraph.connection.status.value in setOf(
                dev.trainchat.connect.ConnectionStatus.Reconnecting,
                dev.trainchat.connect.ConnectionStatus.Failed,
            )
        }
        awaitUntil { appGraph.chat.historyRoom.value == RoomId.of(p) || appGraph.chat.historyIssue.value != null }
    }

    private fun startActiveRoom(p: PairingPayload = payload()) {
        appGraph.init(context)
        drain()
        joinGuest(p)
        drain()
        appGraph.transport.setRoomId(RoomId.of(p))
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        switchRoom(RoomId.of(p))
        drain()
        assertEquals(RoomId.of(p), appGraph.chat.historyRoom.value)
        assertTrue(
            "active room must be ready (issue=${appGraph.chat.historyIssue.value}, expected=${appGraph.connection.lastPayload.value})",
            appGraph.chat.isChatReady(),
        )
    }

    @Test
    fun `system text renders join leave play pause and ignores unknown events`() {
        startActiveRoom()
        val actor = "Аня"
        val kinds = listOf(
            dev.trainchat.proto.SystemEventKind.Join to context.getString(dev.trainchat.R.string.system_join, actor),
            dev.trainchat.proto.SystemEventKind.Leave to context.getString(dev.trainchat.R.string.system_leave, actor),
            dev.trainchat.proto.SystemEventKind.Play to context.getString(dev.trainchat.R.string.system_play, actor),
            dev.trainchat.proto.SystemEventKind.Pause to context.getString(dev.trainchat.R.string.system_pause, actor),
        )
        for ((kind, _) in kinds) {
            appGraph.transport.broadcastSystem(kind, actor)
            drain()
        }
        appGraph.transport.broadcastSystem(dev.trainchat.proto.SystemEventKind.Unknown("future"), actor)
        drain()

        awaitUntil { appGraph.chat.messages.value.count { it.isSystem } == kinds.size }
        val systemTexts = appGraph.chat.messages.value.filter { it.isSystem }.map { it.text }
        assertEquals(kinds.map { it.second }, systemTexts)
    }

    @Test
    fun `system text falls back to default actor name when actor is null`() {
        startActiveRoom()
        val fallback = context.getString(dev.trainchat.R.string.system_actor_fallback)

        appGraph.transport.broadcastSystem(dev.trainchat.proto.SystemEventKind.Join, null)
        drain()
        awaitUntil { appGraph.chat.messages.value.any { it.isSystem } }

        assertEquals(
            listOf(context.getString(dev.trainchat.R.string.system_join, fallback)),
            appGraph.chat.messages.value.filter { it.isSystem }.map { it.text },
        )
    }

    @Test
    fun `requestOpenChat increments events only after initialization and consume checks the tick`() {
        appGraph.init(context)
        drain()
        val before = appGraph.openChatEvents.value

        appGraph.requestOpenChat()
        assertEquals(before + 1, appGraph.openChatEvents.value)
        appGraph.consumeOpenChat(appGraph.openChatEvents.value)
        assertEquals(0, appGraph.openChatEvents.value)
        appGraph.consumeOpenChat(99)
        assertEquals(0, appGraph.openChatEvents.value)
        appGraph.init(context)
        assertEquals("repeat init is ignored", 0, appGraph.openChatEvents.value)
    }

    @Test
    fun `opening a room only starts the foreground service after nearby permission is granted`() {
        appGraph.init(context)
        drain()
        val app = Shadows.shadowOf(context.applicationContext as android.app.Application)
        val permissions = UiBlePermissions.required()
        for (status in listOf(dev.trainchat.connect.ConnectionStatus.StartingBle, dev.trainchat.connect.ConnectionStatus.Searching)) {
            app.denyPermissions(*permissions)
            app.clearStartedServices()
            appGraph.connection.setStatusForTest(status)
            drain()
            appGraph.refreshSessionNotification()
            assertFalse(app.allStartedServices.any { it.component?.className == "dev.trainchat.service.ChatSyncService" })
            app.grantPermissions(*permissions)
            appGraph.refreshSessionNotification()
            assertTrue(app.allStartedServices.any { it.component?.className == "dev.trainchat.service.ChatSyncService" })
        }
    }

    @Test
    fun `refreshSessionNotification runs for active statuses and skips inactive ones`() {
        appGraph.init(context)
        drain()
        val p = payload()

        joinGuest(p)
        drain()
        val shadowApp = Shadows.shadowOf(context.applicationContext as android.app.Application)
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        drain()
        shadowApp.clearStartedServices()
        appGraph.refreshSessionNotification()
        drain()
        assertTrue(
            "active session must attempt to start the foreground service",
            shadowApp.allStartedServices.any { it.component?.className == "dev.trainchat.service.ChatSyncService" },
        )

        shadowApp.clearStartedServices()
        for (status in listOf(
            dev.trainchat.connect.ConnectionStatus.Idle,
            dev.trainchat.connect.ConnectionStatus.RoomClosed,
            dev.trainchat.connect.ConnectionStatus.Failed,
        )) {
            appGraph.connection.setStatusForTest(status)
            appGraph.refreshSessionNotification()
        }
        drain()
        assertTrue("inactive statuses must not start the service", shadowApp.allStartedServices.isEmpty())
    }

    @Test
    fun `disconnectFromNotification accepts only the live session of an active connection`() {
        appGraph.init(context)
        drain()
        joinGuest(payload())
        drain()
        val sessionId = checkNotNull(appGraph.connection.sessionInstanceId.value)
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        appGraph.disconnectFromNotification("stale-session")
        drain()
        assertTrue(DiagnosticsLog.entries.value.any { it.contains("устаревшее отключение") })

        DiagnosticsLog.clear()
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        appGraph.disconnectFromNotification(sessionId)
        drain()
        assertTrue(DiagnosticsLog.entries.value.any { it.contains("отключение из шторки") })
    }

    @Test
    fun `sendFromNotification rejects inactive statuses unready chat and room mismatch`() {
        appGraph.init(context)
        drain()
        val p = payload()
        joinGuest(p)
        drain()
        val sessionId = checkNotNull(appGraph.connection.sessionInstanceId.value)
        val roomId = RoomId.of(p)
        switchRoom("other-room")
        drain()
        var results = mutableListOf<Boolean>()
        val send = { text: String, session: String?, status: dev.trainchat.connect.ConnectionStatus, room: String ->
            appGraph.connection.setStatusForTest(status)
            appGraph.sendFromNotification(
                roomId = room,
                processToken = appGraph.notificationProcessToken,
                sessionInstanceId = session,
                text = text,
                onResult = { results += it },
            )
            drain()
        }

        send("Привет", sessionId, dev.trainchat.connect.ConnectionStatus.Idle, roomId)
        send("Привет", sessionId, dev.trainchat.connect.ConnectionStatus.RoomClosed, roomId)
        send("Привет", sessionId, dev.trainchat.connect.ConnectionStatus.Failed, roomId)
        send("Привет", null, dev.trainchat.connect.ConnectionStatus.Connected, roomId)
        send("Привет", sessionId, dev.trainchat.connect.ConnectionStatus.Connected, roomId)
        assertEquals(listOf(false, false, false, false, false), results)

        switchRoom(roomId)
        drain()
        results = mutableListOf()
        send("Привет", sessionId, dev.trainchat.connect.ConnectionStatus.Connected, "other-room")
        assertEquals(listOf(false), results)
        val delivery = kotlinx.coroutines.CompletableDeferred<Boolean>()
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        appGraph.sendFromNotification(
            roomId = roomId,
            processToken = appGraph.notificationProcessToken,
            sessionInstanceId = sessionId,
            text = "Привет",
            onResult = { delivery.complete(it) },
        )
        awaitUntil { delivery.isCompleted }
        assertEquals(
            "unconnected transport must report a failed send",
            false,
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeout(5_000) { delivery.await() }
            },
        )
    }

    @Test
    fun `chat readiness requires connected or reconnecting status and expected room`() {
        appGraph.init(context)
        drain()
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        assertFalse("no history room before a session", appGraph.isChatSessionReady())

        val p = payload()
        startActiveRoom(p)
        assertTrue(appGraph.isChatSessionReady())
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Reconnecting)
        assertTrue(appGraph.isChatSessionReady())
        for (status in listOf(
            dev.trainchat.connect.ConnectionStatus.Idle,
            dev.trainchat.connect.ConnectionStatus.Hosting,
            dev.trainchat.connect.ConnectionStatus.RoomClosed,
            dev.trainchat.connect.ConnectionStatus.Failed,
        )) {
            appGraph.connection.setStatusForTest(status)
            assertFalse(appGraph.isChatSessionReady())
        }

        switchRoom("different-room")
        drain()
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        assertFalse("expected room mismatch must not report ready", appGraph.isChatSessionReady())
        switchRoom(RoomId.of(p))
        drain()
        assertTrue(appGraph.isChatSessionReady())
    }

    @Test
    fun `saved session restoration handles host guest and missing payload`() {
        appGraph.init(context)
        drain()
        assertFalse(appGraph.hasSavedSession())
        assertFalse(appGraph.restoreLastSession())

        RoomHistoryRepository.init(context)
        RoomHistoryRepository.saveSessionAsync("host", payload(withWifi = true))
        RoomHistoryRepository.awaitWritesForTests()
        assertFalse("hotspot payload is not restorable", appGraph.hasSavedSession())

        RoomHistoryRepository.saveSessionAsync("host", payload())
        RoomHistoryRepository.awaitWritesForTests()
        assertTrue(appGraph.hasSavedSession())
        assertTrue("host role restores as host", appGraph.restoreLastSession())
        drain()
        appGraph.connection.disconnect()
        drain()

        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()
        assertTrue(appGraph.hasSavedSession())
        assertFalse("guest role restores as guest", appGraph.restoreLastSession())
        drain()
        appGraph.connection.disconnect()
        drain()

        RoomHistoryRepository.clearLastSessionAsync()
        RoomHistoryRepository.awaitWritesForTests()
        assertFalse(appGraph.hasSavedSession())
        assertFalse(appGraph.restoreLastSession())
    }

    @Test
    fun `retryChatHistory handles no issue and read issue from corrupt history`() {
        appGraph.init(context)
        drain()
        appGraph.retryChatHistory()
        drain()
        assertFalse(appGraph.isChatSessionReady())

        val p = payload()
        val roomId = RoomId.of(p)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(roomId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val historyDir = java.io.File(context.filesDir, "chat-history")
        check(historyDir.mkdirs() || historyDir.isDirectory)
        java.io.File(historyDir, "history-$digest.enc").writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))

        joinGuest(p)
        drain()
        appGraph.connection.setStatusForTest(dev.trainchat.connect.ConnectionStatus.Connected)
        switchRoom(roomId)
        appGraph.chat.activateRoom()
        awaitUntil { appGraph.chat.historyIssue.value != null }
        assertEquals(
            "corrupt room history must publish a Read issue (diag=${DiagnosticsLog.entries.value.takeLast(5)})",
            dev.trainchat.chat.HistoryIssue.Read,
            appGraph.chat.historyIssue.value,
        )
        appGraph.retryChatHistory()
        drain()
        assertEquals(
            "retry of a corrupt history file keeps the Read issue",
            dev.trainchat.chat.HistoryIssue.Read,
            appGraph.chat.historyIssue.value,
        )
        java.io.File(historyDir, "history-$digest.enc").delete()
    }

    @Test
    fun `setAppVisible handles visible and hidden transitions`() {
        startActiveRoom()
        appGraph.setAppVisible(true)
        drain()
        appGraph.setAppVisible(false)
        drain()
        assertTrue(appGraph.chat.messages.value.isEmpty())
    }

    private class ToggleCipher : RoomHistoryCipher {
        var failEncrypt = false
        var failDecrypt = false

        override fun encrypt(plain: ByteArray): ByteArray {
            if (failEncrypt) throw java.io.IOException("injected encrypt failure")
            return ByteArray(28) { 0x11 } + plain
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = false

        override fun decrypt(bytes: ByteArray): ByteArray {
            if (failDecrypt) throw java.io.IOException("injected decrypt failure")
            return bytes.copyOfRange(28, bytes.size)
        }

        override fun resetKey() = Unit
    }
}
