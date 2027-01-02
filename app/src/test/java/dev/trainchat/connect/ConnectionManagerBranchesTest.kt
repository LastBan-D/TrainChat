package dev.trainchat.connect

import android.Manifest
import android.content.ContextWrapper
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.transport.FrameChannel
import dev.trainchat.transport.Link
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConnectionManagerBranchesTest {

    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()
    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { 3 })

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
    }

    private fun CoroutineScope.manager(
        openLink: suspend (String, Int, Network?) -> Link = { _, _, _ -> closedLink() },
    ): ConnectionManager = ConnectionManager(
        context = context,
        scope = this,
        deviceName = "Host",
        transport = SwitchableTransport(this),
        openLink = { openLink("127.0.0.1", it.port, null) },
    )

    private fun closedLink(): Link = object : Link {
        override val incoming: Flow<ByteArray> = emptyFlow()
        override suspend fun send(payload: ByteArray) = Unit
        override suspend fun close() = Unit
    }

    private fun payload() = PairingPayload(
        port = 8988,
        pskBase64 = psk,
        displayName = "Host",
        hostAddress = "127.0.0.1",
    )

    private suspend fun ConnectionManager.awaitPairing(): PairingPayload = withTimeout(5_000) { pairing.first { it != null } }!!

    private suspend fun ConnectionManager.awaitStatus(expected: ConnectionStatus) {
        withTimeout(5_000) { status.first { it == expected } }
    }

    @Test
    fun `disconnect resets status and clears failure state`() = runTest {
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        val manager = backgroundScope.manager()

        manager.startHosting()
        withContext(Dispatchers.Default) { manager.awaitStatus(ConnectionStatus.Failed) }

        val expectedMessage = context.getString(R.string.connection_ble_permission)
        assertEquals(ConnectionStatus.Failed, manager.status.value)
        assertEquals(ConnectionFailure(ConnectionFailureKind.PERMISSION, expectedMessage), manager.failure.value)
        assertEquals(expectedMessage, manager.error.value)
        assertNotNull(manager.sessionInstanceId.value)
        assertTrue(manager.isHost)

        manager.disconnect()

        assertEquals(ConnectionStatus.Idle, manager.status.value)
        assertNull(manager.error.value)
        assertNull(manager.failure.value)
        assertNull(manager.pairing.value)
        assertNull(manager.sessionInstanceId.value)
        assertFalse(manager.isHost)
    }

    @Test
    fun `published pairing already has the matching room binding`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val manager = scope.manager()
        try {
            // Observe synchronously on the publishing thread, before its next statement.
            val snapshot = async(Dispatchers.Unconfined) {
                val published = manager.pairing.first { it != null }
                published to manager.lastPayload.value
            }
            manager.startLoopback()
            val (published, bound) = withTimeout(5_000) { snapshot.await() }
            assertNotNull(published)
            assertEquals(published, bound)
        } finally {
            manager.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `closeRoom disconnects after the grace delay`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var manager: ConnectionManager? = null
        try {
            val created = scope.manager()
            manager = created
            created.startLoopback(port = 0, bindHost = "127.0.0.1")
            val payload = created.awaitPairing()
            assertTrue(payload.port > 0)
            assertNotNull(created.lastPayload.value)
            assertNotNull(created.sessionInstanceId.value)

            created.closeRoom()
            created.awaitStatus(ConnectionStatus.Idle)
            assertNull(created.pairing.value)
            assertNull(created.lastPayload.value)
            assertNull(created.sessionInstanceId.value)
        } finally {
            manager?.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `starting a new room immediately after closeRoom cancels the old disconnect`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var manager: ConnectionManager? = null
        try {
            val created = scope.manager()
            manager = created
            created.startLoopback(port = 0, bindHost = "127.0.0.1")
            created.awaitPairing()

            created.closeRoom()
            created.startLoopback(port = 0, bindHost = "127.0.0.1")
            created.awaitPairing()
            // The delayed disconnect from closeRoom fires within 150 ms.
            delay(400)

            assertEquals(ConnectionStatus.Hosting, created.status.value)
            assertNotNull(created.pairing.value)
            assertNotNull(created.sessionInstanceId.value)
        } finally {
            manager?.disconnect()
            scope.cancel()
        }
    }

    @Test
    fun `closeEstablished ignores null and closes an unowned session and channel`() = runTest {
        val manager = backgroundScope.manager()
        manager.closeEstablished(null)

        val channel = SecureChannel(
            raw = EmptyFrameChannel(),
            psk = ByteArray(32) { 4 },
            role = Role.HOST,
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val session = MessageSession(
            channel = channel,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val established = ConnectionManager.Established(session, channel)

        manager.closeEstablished(established)
        runCurrent()
        assertEquals(MessageSessionState.Closed, session.state.value)
        assertEquals(SecureChannelState.Closed, channel.state.value)

        // A repeated close of the same already-closed attempt stays harmless.
        manager.closeEstablished(established)
        runCurrent()
        assertEquals(MessageSessionState.Closed, session.state.value)
        assertEquals(SecureChannelState.Closed, channel.state.value)
    }

    @Test
    fun `missing advertise permission fails hosting with a localized BLE error`() = runTest {
        shadowOf(context).grantPermissions(Manifest.permission.BLUETOOTH_SCAN)
        shadowOf(context).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
        val manager = backgroundScope.manager()
        manager.startHosting()
        withContext(Dispatchers.Default) { manager.awaitStatus(ConnectionStatus.Failed) }

        val expectedMessage = context.getString(R.string.connection_ble_permission)
        assertEquals(ConnectionStatus.Failed, manager.status.value)
        assertEquals(ConnectionFailure(ConnectionFailureKind.PERMISSION, expectedMessage), manager.failure.value)
        assertEquals(expectedMessage, manager.error.value)
        assertNull(manager.pairing.value)
        assertTrue(manager.isHost)
    }

    @Test
    fun `guest join over a closed link retries and stops after disconnect`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var manager: ConnectionManager? = null
        try {
            val opened = AtomicInteger()
            val created = scope.manager(openLink = { _, _, _ ->
                opened.incrementAndGet()
                closedLink()
            })
            manager = created
            created.joinAt(payload(), "127.0.0.1")
            created.awaitStatus(ConnectionStatus.Reconnecting)

            assertNotNull(created.lastPayload.value)
            assertNull(created.pairing.value)
            assertTrue("attempt should have opened a link", opened.get() >= 1)

            created.disconnect()
            val opensAfterDisconnect = opened.get()
            // Longer than the first 1 s reconnect backoff.
            delay(1_500)

            assertEquals(ConnectionStatus.Idle, created.status.value)
            assertNull(created.lastPayload.value)
            assertEquals(opensAfterDisconnect, opened.get())
        } finally {
            manager?.disconnect()
            scope.cancel()
        }
    }

    /** Канал без трафика: нужен только как объект для закрытия в closeEstablished. */
    private class EmptyFrameChannel : FrameChannel {
        override val incoming: Flow<ByteArray> = emptyFlow()

        override suspend fun send(payload: ByteArray) = Unit
    }
}
