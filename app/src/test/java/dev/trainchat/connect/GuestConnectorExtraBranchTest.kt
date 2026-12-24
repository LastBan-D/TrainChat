package dev.trainchat.connect

import android.Manifest
import android.content.ContextWrapper
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.DiscoveredHost
import dev.trainchat.net.WifiConnector
import dev.trainchat.net.WifiSetupException
import dev.trainchat.proto.CloseReason
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import java.util.Base64
import kotlin.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Extra GuestConnector branches for discovery retry and stale failures. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [GuestConnectorBranchesTest.ScriptedConnectivityManager::class])
class GuestConnectorExtraBranchTest {
    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()
    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        @Suppress("DEPRECATION")
        context.getSystemService(WifiManager::class.java).isWifiEnabled = true
        GuestConnectorBranchesTest.ScriptedConnectivityManager.reset()
    }

    @After
    fun tearDown() {
        GuestConnectorBranchesTest.ScriptedConnectivityManager.reset()
    }

    private fun payload(wifi: Boolean = false, hostAddress: String? = "127.0.0.1") = PairingPayload(
        port = 8988,
        pskBase64 = psk,
        displayName = "Host",
        wifiSsid = if (wifi) "Room" else null,
        wifiPassword = if (wifi) "password123" else null,
        hostAddress = hostAddress,
    )

    private fun backoff() = object : BackoffPolicy() {
        override fun delayFor(attempt: Int): Duration = Duration.ZERO
    }

    private fun fakeLink(): Link = object : Link {
        override val incoming: Flow<ByteArray> = emptyFlow()
        override suspend fun send(payload: ByteArray) = Unit
        override suspend fun close() = Unit
    }

    @Test
    fun `wifi payload without gateway or payload address falls back to discovery`() = runBlocking(Dispatchers.Default) {
        GuestConnectorBranchesTest.ScriptedConnectivityManager.gateway = null
        val targets = mutableListOf<String>()
        var discoveries = 0
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { address, _, _ ->
                targets += address
                fakeLink()
            },
            discover = { _, _, _ ->
                discoveries++
                DiscoveredHost("10.0.0.9", "Host")
            },
        )
        val lifecycle = LifecycleStub { _, _ -> CloseReason.RoomClosed }

        connector.run(payload(wifi = true, hostAddress = null), manualHost = null, lifecycle = lifecycle)

        assertEquals(1, discoveries)
        assertEquals(listOf("10.0.0.9"), targets)
        assertEquals(listOf(CloseReason.RoomClosed), lifecycle.closed)
        assertTrue(lifecycle.statuses.contains(ConnectionStatus.Searching))
    }

    @Test
    fun `discovery miss without payload address never retries payload address`() = runBlocking(Dispatchers.Default) {
        var discoveries = 0
        val targets = mutableListOf<String>()
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { address, _, _ ->
                targets += address
                fakeLink()
            },
            discover = { _, _, _ ->
                discoveries++
                if (discoveries == 1) null else DiscoveredHost("10.0.0.10", "Host")
            },
        )
        val lifecycle = LifecycleStub { _, _ -> CloseReason.RoomClosed }

        connector.run(payload(wifi = false, hostAddress = null), manualHost = null, lifecycle = lifecycle)

        assertEquals(2, discoveries)
        assertEquals(listOf("10.0.0.10"), targets)
        assertEquals(listOf(CloseReason.RoomClosed), lifecycle.closed)
        assertTrue(lifecycle.statuses.contains(ConnectionStatus.Reconnecting))
    }

    @Test
    fun `stale peer closed and rejected errors do not notify lifecycle`() = runBlocking(Dispatchers.Default) {
        val peerClosed = object : LifecycleStub() {
            override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
                attempts++
                current = false
                throw PeerClosedException(CloseReason.RoomClosed)
            }
        }
        val peerConnector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        peerConnector.run(payload(), manualHost = "127.0.0.1", lifecycle = peerClosed)
        assertEquals(1, peerClosed.attempts)
        assertTrue(peerClosed.closed.isEmpty())
        assertTrue(peerClosed.errors.isEmpty())

        val rejected = object : LifecycleStub() {
            override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
                attempts++
                current = false
                throw ConnectionRejectedException("bad key")
            }
        }
        val rejectedConnector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        rejectedConnector.run(payload(), manualHost = "127.0.0.1", lifecycle = rejected)
        assertEquals(1, rejected.attempts)
        assertTrue(rejected.closed.isEmpty())
        assertTrue(rejected.errors.isEmpty())
    }

    @Test
    fun `third generic failure with missing payload address clears address without retry flag`() = runBlocking(Dispatchers.Default) {
        var discoveries = 0
        val lifecycle = LifecycleStub { attempt, _ ->
            if (attempt < 4) throw IllegalStateException("tcp failed") else CloseReason.RoomClosed
        }
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
            discover = { _, _, _ ->
                discoveries++
                DiscoveredHost("10.0.0.11", "Host")
            },
        )

        connector.run(payload(wifi = false, hostAddress = null), manualHost = null, lifecycle = lifecycle)

        assertEquals(4, lifecycle.attempts)
        assertEquals("address reset must force fresh discovery after 3 failures", 2, discoveries)
        assertEquals(listOf(CloseReason.RoomClosed), lifecycle.closed)
        assertTrue(lifecycle.errors.isEmpty())
    }

    private open class LifecycleStub(
        private val onConnectedResult: (Int, () -> Unit) -> CloseReason? = { _, _ -> CloseReason.RoomClosed },
    ) : GuestConnector.Lifecycle {
        var current = true
        var attempts = 0
        val statuses = mutableListOf<ConnectionStatus>()
        val wifiFailures = mutableListOf<Int>()
        val closed = mutableListOf<CloseReason>()
        val errors = mutableListOf<Throwable>()

        override fun isCurrent(): Boolean = current
        override fun status(status: ConnectionStatus) {
            statuses += status
        }

        override fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean {
            wifiFailures += failures
            return false
        }

        override fun onClosed(reason: CloseReason) {
            closed += reason
            current = false
        }

        override fun closeChannel() = Unit
        override fun fail(error: Throwable) {
            errors += error
            current = false
        }

        override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
            attempts++
            return onConnectedResult(attempts, onEstablished)
        }
    }
}
