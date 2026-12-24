package dev.trainchat.connect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.RoomId
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.SettingsStore
import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.FakeLinkPair
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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
import org.robolectric.annotation.Config

/** Branch coverage for establishment handshake outcomes without real sockets. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionEstablishmentBranchTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val psk = ByteArray(32) { 7 }

    @Before
    fun setUp() {
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun establishment(
        scope: CoroutineScope,
        transport: SwitchableTransport,
        name: String,
        deviceId: String,
        requireApproval: Boolean = false,
        approved: ConcurrentHashMap<String, ApprovedGuest> = ConcurrentHashMap(),
        peerApproval: PeerApproval = PeerApproval(),
        approvalMutex: Mutex = Mutex(),
        statuses: MutableList<ConnectionStatus> = mutableListOf(),
        authToken: String = "",
        media: MediaInfo? = null,
    ) = ConnectionEstablishment(
        scope = scope,
        transport = transport,
        handshake = SessionHandshake(scope, SoftwareDeviceIdentity),
        deviceName = name,
        localDeviceId = deviceId,
        identity = SoftwareDeviceIdentity,
        localMedia = { media },
        requireApproval = requireApproval,
        authTokenForHello = { _, _ -> authToken },
        approvedGuests = { approved },
        peerApproval = peerApproval,
        approvalMutex = approvalMutex,
        setStatus = { statuses += it },
    )

    @Test
    fun `host approval rejection fails both sides with join rejected`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pair = FakeLinkPair.create()
            val peerApproval = PeerApproval()
            val hostStatuses = mutableListOf<ConnectionStatus>()
            val host = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
                requireApproval = true,
                peerApproval = peerApproval,
                statuses = hostStatuses,
            )
            val guest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
                authToken = "g".repeat(32),
            )

            val hostResult = scope.async { runCatching { host.establish(pair.a, psk, Role.HOST) } }
            val guestResult = scope.async { runCatching { guest.establish(pair.b, psk, Role.GUEST) } }

            val request = peerApproval.current.filterNotNull().first()
            assertEquals("guest-id", request.peer.id)
            assertEquals("Guest", request.peer.name)
            peerApproval.decide(request, false)

            val hostError = hostResult.await().exceptionOrNull()
            assertTrue(hostError is ConnectionRejectedException)
            assertEquals("Подключение гостя отклонено", hostError?.message)
            pair.simulateDisconnect()
            val guestError = guestResult.await().exceptionOrNull()
            assertTrue(guestError is PeerClosedException)
            assertEquals(CloseReason.JoinRejected, (guestError as PeerClosedException).reason)
            assertTrue(hostStatuses.contains(ConnectionStatus.Handshaking))
            assertTrue("host waits for approval when transport has no peers", hostStatuses.contains(ConnectionStatus.WaitingApproval))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `approval timeout maps to host io error and guest approval timeout close`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val pair = FakeLinkPair.create()
            val peerApproval = PeerApproval()
            val hostStatuses = mutableListOf<ConnectionStatus>()
            val host = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
                requireApproval = true,
                peerApproval = peerApproval,
                statuses = hostStatuses,
            )
            val guest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
                authToken = "t".repeat(32),
            )

            val hostResult = scope.async { runCatching { host.establish(pair.a, psk, Role.HOST) } }
            val guestResult = scope.async { runCatching { guest.establish(pair.b, psk, Role.GUEST) } }
            assertNotNull(peerApproval.current.filterNotNull().first())

            advanceTimeBy(60_001)
            runCurrent()
            advanceTimeBy(60_001)
            runCurrent()

            val hostError = hostResult.await().exceptionOrNull()
            assertTrue(hostError is IOException)
            assertEquals("Хост не ответил на запрос подключения", hostError?.message)
            pair.simulateDisconnect()
            val guestError = guestResult.await().exceptionOrNull()
            assertTrue(guestError is IOException)
            assertEquals("Хост не подтвердил подключение вовремя", guestError?.message)
            assertTrue(hostStatuses.contains(ConnectionStatus.WaitingApproval))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `approved guest connects once and reconnect reuses stored approval`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val token = "a".repeat(32)
            val hostKey = SoftwareDeviceIdentity.publicKeyBase64()
            val approvals = ConcurrentHashMap<String, ApprovedGuest>()
            val firstPair = FakeLinkPair.create()
            val firstApproval = PeerApproval()
            val firstHostStatuses = mutableListOf<ConnectionStatus>()
            val firstHost = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
                requireApproval = true,
                approved = approvals,
                peerApproval = firstApproval,
                statuses = firstHostStatuses,
            )
            val firstGuest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
                authToken = token,
            )

            val firstHostResult = scope.async {
                runCatching {
                    firstHost.establish(
                        firstPair.a,
                        psk,
                        Role.HOST,
                        onHandshakeFinished = { /* no-op */ },
                    )
                }
            }
            val firstGuestResult = scope.async {
                runCatching {
                    firstGuest.establish(
                        firstPair.b,
                        psk,
                        Role.GUEST,
                        pinnedHostSigningKey = hostKey,
                    )
                }
            }

            val request = firstApproval.current.filterNotNull().first()
            firstApproval.decide(request, true)
            val hostEstablished = firstHostResult.await().getOrThrow()
            assertEquals(
                ApprovedGuest("guest-id", hostKey),
                approvals[token],
            )
            assertTrue(firstHostStatuses.contains(ConnectionStatus.WaitingApproval))

            hostEstablished.session.send(Welcome(deviceName = "Host", media = MediaInfo(name = "film.mp4")))
            val guestEstablished = firstGuestResult.await().getOrThrow()
            assertTrue(guestEstablished.session.welcomeReceived.value)
            assertEquals("Host", guestEstablished.session.peer.value?.name)
            assertEquals("film.mp4", guestEstablished.session.peer.value?.media?.name)
            assertEquals(MessageSessionState.Ready, guestEstablished.session.state.value)
            assertEquals(hostKey, SettingsStore.pinnedHostKey(RoomId.signingIdOfPsk(psk)))

            // Second connection with the same approved guest token skips the dialog.
            val secondPair = FakeLinkPair.create()
            val secondApproval = PeerApproval()
            val secondHostStatuses = mutableListOf<ConnectionStatus>()
            val secondHost = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
                requireApproval = true,
                approved = approvals,
                peerApproval = secondApproval,
                statuses = secondHostStatuses,
            )
            val secondGuest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
                authToken = token,
            )
            val secondHostResult = scope.async { runCatching { secondHost.establish(secondPair.a, psk, Role.HOST) } }
            val secondGuestResult = scope.async {
                runCatching { secondGuest.establish(secondPair.b, psk, Role.GUEST, pinnedHostSigningKey = hostKey) }
            }
            val secondHostEstablished = secondHostResult.await().getOrThrow()
            assertNull("already approved guest must not open approval dialog", secondApproval.current.value)
            assertFalse(secondHostStatuses.contains(ConnectionStatus.WaitingApproval))
            secondHostEstablished.session.send(Welcome(deviceName = "Host"))
            val secondGuestEstablished = secondGuestResult.await().getOrThrow()
            assertTrue(secondGuestEstablished.session.welcomeReceived.value)
            assertNull(secondApproval.current.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `guest unpinned host key is stored on first trusted connection`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val roomKey = ByteArray(32) { 9 }
            val pair = FakeLinkPair.create()
            val host = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
            )
            val guest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
            )
            val hostResult = scope.async { runCatching { host.establish(pair.a, roomKey, Role.HOST) } }
            val guestResult = scope.async {
                runCatching { guest.establish(pair.b, roomKey, Role.GUEST, pinnedHostSigningKey = null) }
            }
            val hostEstablished = hostResult.await().getOrThrow()
            hostEstablished.session.send(Welcome(deviceName = "Host"))
            guestResult.await().getOrThrow()

            assertEquals(
                SoftwareDeviceIdentity.publicKeyBase64(),
                SettingsStore.pinnedHostKey(RoomId.signingIdOfPsk(roomKey)),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `stale guest attempt fails before pinning host key`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val pair = FakeLinkPair.create()
            val host = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
            )
            val guest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
            )
            val hostResult = scope.async { runCatching { host.establish(pair.a, psk, Role.HOST) } }
            val guestResult = scope.async {
                runCatching {
                    guest.establish(pair.b, psk, Role.GUEST, isStillWanted = { false })
                }
            }

            assertTrue("host handshake still completes", hostResult.await().isSuccess)
            val guestError = guestResult.await().exceptionOrNull()
            assertTrue(guestError is ConnectionRejectedException)
            assertEquals("Комната закрыта", guestError?.message)
            assertNull(SettingsStore.pinnedHostKey(RoomId.signingIdOfPsk(psk)))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `host stale before approval and after approval rejects with room closed`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // requireApproval = false: the post-handshake stale check closes the room.
            val pair = FakeLinkPair.create()
            val host = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
            )
            val guest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
            )
            val hostResult = scope.async {
                runCatching { host.establish(pair.a, psk, Role.HOST, isStillWanted = { false }) }
            }
            val guestResult = scope.async { runCatching { guest.establish(pair.b, psk, Role.GUEST) } }

            val hostError = hostResult.await().exceptionOrNull()
            assertTrue(hostError is ConnectionRejectedException)
            assertEquals("Комната закрыта", hostError?.message)
            pair.simulateDisconnect()
            val guestError = guestResult.await().exceptionOrNull()
            assertTrue(guestError is PeerClosedException)
            assertEquals(CloseReason.RoomClosed, (guestError as PeerClosedException).reason)

            // requireApproval = true: stale before entering the approval wait.
            val approvalPair = FakeLinkPair.create()
            val approvalHost = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
                requireApproval = true,
            )
            val approvalGuest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
                authToken = "s".repeat(32),
            )
            val approvalHostResult = scope.async {
                runCatching { approvalHost.establish(approvalPair.a, psk, Role.HOST, isStillWanted = { false }) }
            }
            val approvalGuestResult = scope.async {
                runCatching { approvalGuest.establish(approvalPair.b, psk, Role.GUEST) }
            }
            val approvalHostError = approvalHostResult.await().exceptionOrNull()
            assertTrue(approvalHostError is ConnectionRejectedException)
            assertEquals("Комната закрыта", approvalHostError?.message)
            approvalPair.simulateDisconnect()
            assertTrue(approvalGuestResult.await().exceptionOrNull() is IOException)

            // requireApproval = true: stale after the guest was approved.
            val latePair = FakeLinkPair.create()
            val lateApproval = PeerApproval()
            var wantedChecks = 0
            val lateHost = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Host",
                deviceId = "host-id",
                requireApproval = true,
                peerApproval = lateApproval,
            )
            val lateGuest = establishment(
                scope = scope,
                transport = SwitchableTransport(scope),
                name = "Guest",
                deviceId = "guest-id",
                authToken = "l".repeat(32),
            )
            val lateHostResult = scope.async {
                runCatching {
                    lateHost.establish(
                        latePair.a,
                        psk,
                        Role.HOST,
                        isStillWanted = { ++wantedChecks == 1 },
                    )
                }
            }
            val lateGuestResult = scope.async {
                runCatching { lateGuest.establish(latePair.b, psk, Role.GUEST) }
            }
            val lateRequest = lateApproval.current.filterNotNull().first()
            lateApproval.decide(lateRequest, true)
            val lateError = lateHostResult.await().exceptionOrNull()
            assertTrue(lateError is ConnectionRejectedException)
            assertEquals("Комната закрыта", lateError?.message)
            latePair.simulateDisconnect()
            assertTrue(lateGuestResult.await().exceptionOrNull() is IOException)
        } finally {
            scope.cancel()
        }
    }
}
