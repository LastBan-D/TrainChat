package dev.trainchat.connect

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.proto.Bye
import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.FakeLinkPair
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Connection manager branches driven by fake links and scripted Wi-Fi outcomes. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [GuestConnectorBranchesTest.ScriptedConnectivityManager::class])
class ConnectionManagerExtraCoverageTest {
    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        DiagnosticsLog.clear()
        GuestConnectorBranchesTest.ScriptedConnectivityManager.reset()
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        @Suppress("DEPRECATION")
        context.getSystemService(WifiManager::class.java).isWifiEnabled = true
    }

    @After
    fun tearDown() {
        GuestConnectorBranchesTest.ScriptedConnectivityManager.reset()
        DiagnosticsLog.clear()
    }

    private fun wifiPayload() = PairingPayload(
        port = 8988,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
        displayName = "Host",
        wifiSsid = "Room",
        wifiPassword = "password123",
        hostAddress = "127.0.0.1",
    )

    @Test
    fun `guest join with wifi permission denied fails with localized permission error`() = runTest {
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val manager = ConnectionManager(
                context = context,
                scope = scope,
                deviceName = "Guest",
                transport = SwitchableTransport(scope),
                openLink = { _, _, _ -> error("permission failure must happen before opening a link") },
                localAddressEntries = { emptyList() },
            )
            manager.join(wifiPayload())
            runCurrent()

            assertEquals(ConnectionStatus.Failed, manager.status.value)
            assertEquals(ConnectionFailureKind.PERMISSION, manager.failure.value?.kind)
            assertEquals(context.getString(R.string.connection_wifi_permission), manager.error.value)
            assertEquals(context.getString(R.string.connection_wifi_permission), manager.failure.value?.message)
            assertFalse(manager.isHost)
            assertNotNull(manager.sessionInstanceId.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `transient wifi unavailable retries once then gives up`() = runTest {
        GuestConnectorBranchesTest.ScriptedConnectivityManager.autoUnavailable = true
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val manager = ConnectionManager(
                context = context,
                scope = scope,
                deviceName = "Guest",
                transport = SwitchableTransport(scope),
                openLink = { _, _, _ -> error("wifi connect must fail before opening a link") },
                localAddressEntries = { emptyList() },
            )
            manager.join(wifiPayload())
            runCurrent()

            assertEquals(ConnectionStatus.Reconnecting, manager.status.value)
            assertNull("first transient outage must not fail the room", manager.failure.value)

            advanceTimeBy(1_001)
            runCurrent()

            assertEquals(ConnectionStatus.Failed, manager.status.value)
            assertEquals(ConnectionFailureKind.NETWORK_UNAVAILABLE, manager.failure.value?.kind)
            assertEquals(context.getString(R.string.connection_wifi_give_up), manager.error.value)
            assertTrue(GuestConnectorBranchesTest.ScriptedConnectivityManager.connectAttempts >= 2)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `guest connects over fake link and closeRoom sends bye then resets state`() = runTest {
        val fake = newFakeConnection()
        try {
            val hostEstablished = connectFakeGuest(fake)
            assertEquals(ConnectionStatus.Connected, fake.manager.status.value)
            assertEquals("Host", fake.manager.peer.value?.name)
            assertEquals("film.mp4", fake.manager.peer.value?.media?.name)
            assertEquals("Guest", hostEstablished.session.peer.value?.name)
            assertEquals("guest-id", hostEstablished.session.peer.value?.id)
            assertNotNull(fake.manager.sessionInstanceId.value)
            assertNull(fake.manager.failure.value)
            assertEquals(
                listOf(Triple("guest", fake.payload, "connected")),
                fake.history.saved.value,
            )

            fake.manager.closeRoom()
            assertEquals(
                CloseReason.RoomClosed,
                hostEstablished.session.peerClosed.first { it == CloseReason.RoomClosed },
            )
            assertTrue(DiagnosticsLog.entries.value.any { it.contains("комната: закрытие (GUEST)") })

            advanceTimeBy(151)
            runCurrent()

            assertEquals(ConnectionStatus.Idle, fake.manager.status.value)
            assertNull(fake.manager.lastPayload.value)
            assertNull(fake.manager.peer.value)
            assertNull(fake.manager.sessionInstanceId.value)
            assertFalse(fake.manager.isHost)
            assertTrue(fake.history.cleared >= 1)
        } finally {
            fake.cleanup()
        }
    }

    @Test
    fun `host bye room closed moves guest to RoomClosed failure`() = runTest {
        val fake = newFakeConnection()
        try {
            val hostEstablished = connectFakeGuest(fake)
            hostEstablished.session.send(Bye(reason = CloseReason.RoomClosed))
            fake.manager.status.first { it == ConnectionStatus.RoomClosed }
            DiagnosticsLog.entries.first { entries -> entries.any { it.contains("ROOM_CLOSED") } }

            assertEquals(ConnectionStatus.RoomClosed, fake.manager.status.value)
            assertEquals(ConnectionFailureKind.ROOM_CLOSED, fake.manager.failure.value?.kind)
            assertEquals(context.getString(R.string.connection_room_closed_by_host), fake.manager.error.value)
            assertEquals(context.getString(R.string.connection_room_closed_by_host), fake.manager.failure.value?.message)
            assertTrue(fake.history.cleared >= 1)
            assertNull(fake.manager.peer.value)
        } finally {
            fake.cleanup()
        }
    }

    @Test
    fun `rejected approval on host fails guest with join rejected`() = runTest {
        val fake = newFakeConnection(requireApproval = true)
        try {
            fake.manager.join(fake.payload)
            val request = fake.hostApproval.current.filterNotNull().first()
            assertEquals("guest-id", request.peer.id)

            fake.hostApproval.decide(request, false)
            fake.manager.status.first { it == ConnectionStatus.Failed }
            DiagnosticsLog.entries.first { entries -> entries.any { it.contains("JOIN_REJECTED") } }

            assertEquals(ConnectionStatus.Failed, fake.manager.status.value)
            assertEquals(ConnectionFailureKind.JOIN_REJECTED, fake.manager.failure.value?.kind)
            assertEquals(context.getString(R.string.connection_join_rejected_by_host), fake.manager.error.value)
            assertTrue(fake.history.saved.value.isEmpty())
            assertTrue(fake.history.cleared >= 1)
            assertTrue(fake.hostJob.await().exceptionOrNull() is ConnectionRejectedException)
            assertTrue(fake.hostStatuses.contains(ConnectionStatus.WaitingApproval))
        } finally {
            fake.cleanup()
        }
    }

    @Test
    fun `dropped guest transport detaches owned session and reconnects`() = runTest {
        val fake = newFakeConnection()
        try {
            connectFakeGuest(fake)
            assertEquals(ConnectionStatus.Connected, fake.manager.status.value)
            assertEquals(1, fake.guestTransport.activePeerJobCountForTest())

            fake.pair.simulateDisconnect()
            fake.manager.status.first { it == ConnectionStatus.Reconnecting }

            assertEquals(ConnectionStatus.Reconnecting, fake.manager.status.value)
            assertNull("closed attempt must clear peer", fake.manager.peer.value)
            assertEquals("closed attempt must detach transport session", 0, fake.guestTransport.activePeerJobCountForTest())
            assertNotNull(fake.manager.sessionInstanceId.value)

            fake.manager.disconnect()
            runCurrent()
            assertEquals(ConnectionStatus.Idle, fake.manager.status.value)
            assertNull(fake.manager.sessionInstanceId.value)
        } finally {
            fake.cleanup()
        }
    }

    @Test
    fun `terminal failure closes active peer and ignores a late failure from old attempt`() = runTest {
        val fake = newFakeConnection()
        try {
            connectFakeGuest(fake)
            val failedAttempt = fake.manager.generationForTest()
            assertEquals(1, fake.guestTransport.activePeerJobCountForTest())

            fake.manager.failForTest(IllegalStateException("terminal failure"), failedAttempt)
            runCurrent()

            assertEquals(ConnectionStatus.Failed, fake.manager.status.value)
            assertNotNull(fake.manager.failure.value)
            assertNull(fake.manager.peer.value)
            assertEquals(0, fake.guestTransport.activePeerJobCountForTest())

            fake.manager.join(fake.payload)
            runCurrent()
            assertNull("a new attempt clears the prior failure", fake.manager.failure.value)
            val statusAfterRestart = fake.manager.status.value
            fake.manager.failForTest(IllegalStateException("late old failure"), failedAttempt)

            assertEquals(statusAfterRestart, fake.manager.status.value)
            assertNull("a stale callback cannot fail the new attempt", fake.manager.failure.value)
        } finally {
            fake.cleanup()
        }
    }

    @Test
    fun `closeRoom without role still schedules disconnect and clears history`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val history = RecordingHistory()
            val manager = ConnectionManager(
                context = context,
                scope = scope,
                deviceName = "Guest",
                transport = SwitchableTransport(scope),
                sessionHistory = history,
                localAddressEntries = { emptyList() },
            )
            manager.closeRoom()
            advanceTimeBy(151)
            runCurrent()

            assertEquals(ConnectionStatus.Idle, manager.status.value)
            assertEquals(1, history.cleared)
            assertNull(manager.lastPayload.value)
            assertNull(manager.sessionInstanceId.value)
        } finally {
            scope.cancel()
        }
    }

    private class RecordingHistory : SessionHistory {
        val saved = MutableStateFlow<List<Triple<String, PairingPayload, String>>>(emptyList())
        var cleared = 0

        override fun saveSessionAsync(role: String, payload: PairingPayload, stage: String) {
            saved.value = saved.value + Triple(role, payload, stage)
        }

        override fun clearLastSessionAsync() {
            cleared++
        }
    }

    private class FakeConnection(
        val pair: FakeLinkPair,
        val hostScope: CoroutineScope,
        val guestScope: CoroutineScope,
        val guestTransport: SwitchableTransport,
        val hostApproval: PeerApproval,
        val hostStatuses: MutableList<ConnectionStatus>,
        val hostJob: Deferred<Result<ConnectionManager.Established>>,
        val manager: ConnectionManager,
        val history: RecordingHistory,
        val payload: PairingPayload,
    ) {
        fun cleanup() {
            manager.disconnect()
            guestScope.cancel()
            hostScope.cancel()
        }
    }

    private fun TestScope.newFakeConnection(requireApproval: Boolean = false): FakeConnection {
        val pair = FakeLinkPair.create()
        val psk = ByteArray(32) { 7 }
        val payload = PairingPayload(
            port = 8988,
            pskBase64 = Base64.getEncoder().encodeToString(psk),
            displayName = "Host",
            hostAddress = "127.0.0.1",
        )
        val hostScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val guestScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val hostTransport = SwitchableTransport(hostScope)
        val guestTransport = SwitchableTransport(guestScope)
        val approval = PeerApproval()
        val approvals = ConcurrentHashMap<String, ApprovedGuest>()
        val hostStatuses = mutableListOf<ConnectionStatus>()
        val hostEstablishment = ConnectionEstablishment(
            scope = hostScope,
            transport = hostTransport,
            handshake = SessionHandshake(hostScope, SoftwareDeviceIdentity),
            deviceName = "Host",
            localDeviceId = "host-id",
            identity = SoftwareDeviceIdentity,
            localMedia = { MediaInfo(name = "host.mp4") },
            requireApproval = requireApproval,
            authTokenForHello = { _, _ -> "" },
            approvedGuests = { approvals },
            peerApproval = approval,
            approvalMutex = Mutex(),
            setStatus = { hostStatuses += it },
        )
        val history = RecordingHistory()
        val opened = AtomicInteger()
        val manager = ConnectionManager(
            context = context,
            scope = guestScope,
            deviceName = "Guest",
            transport = guestTransport,
            localDeviceId = "guest-id",
            identity = SoftwareDeviceIdentity,
            localMedia = { MediaInfo(name = "guest.mp4") },
            openLink = { _, _, _ ->
                if (opened.getAndIncrement() == 0) pair.b else awaitCancellation()
            },
            localAddressEntries = { emptyList() },
            sessionHistory = history,
        )
        val hostJob = hostScope.async {
            runCatching { hostEstablishment.establish(pair.a, psk, Role.HOST) }
        }
        return FakeConnection(
            pair = pair,
            hostScope = hostScope,
            guestScope = guestScope,
            guestTransport = guestTransport,
            hostApproval = approval,
            hostStatuses = hostStatuses,
            hostJob = hostJob,
            manager = manager,
            history = history,
            payload = payload,
        )
    }

    private suspend fun connectFakeGuest(fake: FakeConnection): ConnectionManager.Established {
        fake.manager.join(fake.payload)
        val hostEstablished = fake.hostJob.await().getOrThrow()
        hostEstablished.session.send(Welcome(deviceName = "Host", media = MediaInfo(name = "film.mp4")))
        fake.manager.status.first { it == ConnectionStatus.Connected }
        fake.history.saved.first { it.isNotEmpty() }
        return hostEstablished
    }
}
