package dev.trainchat.connect

import android.Manifest
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [GuestConnectorBranchesTest.ScriptedConnectivityManager::class])
class GuestConnectorBranchesTest {

    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()
    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { 7 })

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        @Suppress("DEPRECATION")
        context.getSystemService(WifiManager::class.java).isWifiEnabled = true
        ScriptedConnectivityManager.reset()
    }

    @After
    fun tearDown() {
        ScriptedConnectivityManager.reset()
    }

    private fun payload(
        wifi: Boolean = false,
        hostAddress: String? = "127.0.0.1",
    ) = PairingPayload(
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

    private open class LifecycleStub(
        private val onConnectedResult: (Int, () -> Unit) -> CloseReason? = { _, _ -> CloseReason.RoomClosed },
        private val wifiGiveUpAt: Int = Int.MAX_VALUE,
    ) : GuestConnector.Lifecycle {
        var current = true
        var attempts = 0
        val statuses = mutableListOf<ConnectionStatus>()
        val wifiFailures = mutableListOf<Int>()
        val closed = mutableListOf<CloseReason>()
        val errors = mutableListOf<Throwable>()
        var closes = 0

        override fun isCurrent(): Boolean = current
        open override fun status(status: ConnectionStatus) {
            statuses += status
        }

        override fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean {
            wifiFailures += failures
            return failures >= wifiGiveUpAt
        }

        override fun onClosed(reason: CloseReason) {
            closed += reason
            current = false
        }

        override fun closeChannel() {
            closes++
        }

        override fun fail(error: Throwable) {
            errors += error
            current = false
        }

        open override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
            attempts++
            return onConnectedResult(attempts, onEstablished)
        }
    }

    @Test
    fun `terminal hotspot wifi failure stops before opening a link`() = runBlocking(Dispatchers.Default) {
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        var linkAttempts = 0
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ ->
                linkAttempts++
                fakeLink()
            },
        )
        val lifecycle = LifecycleStub(wifiGiveUpAt = 1)

        connector.run(payload(wifi = true), manualHost = null, lifecycle = lifecycle)

        assertEquals(0, linkAttempts)
        assertEquals(listOf(1), lifecycle.wifiFailures)
        assertEquals(listOf(ConnectionStatus.Connecting), lifecycle.statuses)
    }

    @Test
    fun `transient hotspot wifi failures retry until give up`() = runBlocking(Dispatchers.Default) {
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        val lifecycle = LifecycleStub(wifiGiveUpAt = 3)

        connector.run(payload(wifi = true), manualHost = null, lifecycle = lifecycle)

        assertEquals(listOf(1, 2, 3), lifecycle.wifiFailures)
        assertEquals(3, lifecycle.statuses.count { it == ConnectionStatus.Connecting })
        assertEquals(2, lifecycle.statuses.count { it == ConnectionStatus.Reconnecting })
    }

    @Test
    fun `hotspot connection uses gateway address and falls back to payload address`() = runBlocking(Dispatchers.Default) {
        val targets = mutableListOf<String>()
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { address, _, _ ->
                targets += address
                fakeLink()
            },
        )
        connector.run(payload(wifi = true, hostAddress = "10.0.0.7"), manualHost = null, lifecycle = LifecycleStub())
        assertEquals(listOf("192.168.49.1"), targets)

        ScriptedConnectivityManager.gateway = null
        targets.clear()
        connector.run(payload(wifi = true, hostAddress = "10.0.0.7"), manualHost = null, lifecycle = LifecycleStub())
        assertEquals(listOf("10.0.0.7"), targets)
    }

    @Test
    fun `lost hotspot network triggers reconnect inside the loop`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        var lost = false
        val lifecycle = LifecycleStub(
            onConnectedResult = { attempt, _ ->
                if (attempt == 1 && !lost) {
                    lost = true
                    ScriptedConnectivityManager.lastCallback?.onLost(
                        checkNotNull(ScriptedConnectivityManager.lastNetwork),
                    )
                    null
                } else {
                    CloseReason.RoomClosed
                }
            },
        )

        connector.run(payload(wifi = true), manualHost = null, lifecycle = lifecycle)

        assertEquals(2, lifecycle.attempts)
        assertEquals("lost network must reconnect Wi-Fi once", 2, ScriptedConnectivityManager.connectAttempts)
        assertTrue(lifecycle.statuses.contains(ConnectionStatus.Reconnecting))
        assertEquals(listOf(CloseReason.RoomClosed), lifecycle.closed)
    }

    @Test
    fun `discovery miss then success selects discovered address`() = runBlocking(Dispatchers.Default) {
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
                if (discoveries == 2) DiscoveredHost("10.0.0.9", "Host") else null
            },
        )
        val lifecycle = LifecycleStub(
            onConnectedResult = { attempt, _ ->
                if (attempt == 1) throw IllegalStateException("retry") else CloseReason.RoomClosed
            },
        )

        connector.run(payload(hostAddress = null), manualHost = null, lifecycle = lifecycle)

        assertEquals(2, discoveries)
        assertEquals(listOf("10.0.0.9", "10.0.0.9"), targets)
        assertEquals(listOf(CloseReason.RoomClosed), lifecycle.closed)
    }

    @Test
    fun `approval timeout retries until a terminal close reason`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        val lifecycle = LifecycleStub(
            onConnectedResult = { attempt, _ ->
                if (attempt == 1) CloseReason.ApprovalTimeout else CloseReason.JoinRejected
            },
        )

        connector.run(payload(), manualHost = "127.0.0.1", lifecycle = lifecycle)

        assertEquals(2, lifecycle.attempts)
        assertEquals(listOf(CloseReason.JoinRejected), lifecycle.closed)
    }

    @Test
    fun `peer closed exception reports its reason`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        val lifecycle = LifecycleStub(
            onConnectedResult = { _, _ -> throw PeerClosedException(CloseReason.IdentityConflict) },
        )

        connector.run(payload(), manualHost = "127.0.0.1", lifecycle = lifecycle)

        assertEquals(listOf(CloseReason.IdentityConflict), lifecycle.closed)
        assertTrue(lifecycle.errors.isEmpty())
    }

    @Test
    fun `connection rejected exception fails without retry`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        val lifecycle = LifecycleStub(
            onConnectedResult = { _, _ -> throw ConnectionRejectedException("wrong psk") },
        )

        connector.run(payload(), manualHost = "127.0.0.1", lifecycle = lifecycle)

        assertEquals(1, lifecycle.attempts)
        assertEquals(1, lifecycle.errors.size)
        assertTrue(lifecycle.errors.single() is ConnectionRejectedException)
    }

    @Test
    fun `stale lifecycle generation stops after handshake returns`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        val lifecycle = object : LifecycleStub(
            onConnectedResult = { _, onEstablished ->
                onEstablished()
                CloseReason.RoomClosed
            },
        ) {
            override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
                val result = super.onConnected(link, onEstablished)
                current = false
                return result
            }
        }

        connector.run(payload(), manualHost = "127.0.0.1", lifecycle = lifecycle)

        assertEquals(1, lifecycle.attempts)
        assertTrue(lifecycle.closed.isEmpty())
        assertTrue(lifecycle.statuses.none { it == ConnectionStatus.Reconnecting })
    }

    @Test
    fun `unexpected outer discovery error calls lifecycle fail`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
            discover = { _, _, _ -> throw IllegalStateException("discovery broken") },
        )
        val lifecycle = LifecycleStub(onConnectedResult = { _, _ -> CloseReason.RoomClosed })

        connector.run(payload(hostAddress = null), manualHost = "  ", lifecycle = lifecycle)

        assertEquals(1, lifecycle.errors.size)
        assertEquals("discovery broken", lifecycle.errors.single().message)
    }

    @Test
    fun `every third generic failure releases wifi hotspot`() = runBlocking(Dispatchers.Default) {
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff(),
            openLink = { _, _, _ -> fakeLink() },
        )
        lateinit var lifecycle: LifecycleStub
        lifecycle = LifecycleStub(
            onConnectedResult = { attempt, _ ->
                // The 4th failure stops the loop after the 3rd triggered release.
                if (attempt >= 4) lifecycle.current = false
                throw IllegalStateException("tcp failed")
            },
        )

        connector.run(payload(wifi = true), manualHost = null, lifecycle = lifecycle)

        assertEquals(4, lifecycle.attempts)
        assertEquals("initial connect plus reconnect after release", 2, ScriptedConnectivityManager.connectAttempts)
        assertEquals("host wifi should be released after the 3rd failure", 1, ScriptedConnectivityManager.unregistered)
        assertTrue(lifecycle.errors.isEmpty())
    }

    @Implements(ConnectivityManager::class)
    class ScriptedConnectivityManager : org.robolectric.shadows.ShadowConnectivityManager() {
        companion object {
            var gateway: String? = "192.168.49.1"
            var autoUnavailable: Boolean = false
            var connectAttempts: Int = 0
            var unregistered: Int = 0
            var lastCallback: ConnectivityManager.NetworkCallback? = null
            var lastNetwork: Network? = null

            fun reset() {
                gateway = "192.168.49.1"
                autoUnavailable = false
                connectAttempts = 0
                unregistered = 0
                lastCallback = null
                lastNetwork = null
            }
        }

        @Implementation
        protected override fun requestNetwork(
            request: NetworkRequest,
            callback: ConnectivityManager.NetworkCallback,
            timeoutMs: Int,
        ) {
            connectAttempts++
            super.requestNetwork(request, callback, timeoutMs)
            lastCallback = callback
            if (autoUnavailable) {
                callback.onUnavailable()
            } else {
                val network = network(42)
                lastNetwork = network
                val properties = android.net.LinkProperties()
                if (gateway != null) {
                    properties.dhcpServerAddress = java.net.Inet4Address.getByName(gateway) as java.net.Inet4Address
                }
                setLinkProperties(network, properties)
                callback.onAvailable(network)
            }
        }

        @Implementation
        protected override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            unregistered++
            super.unregisterNetworkCallback(callback)
        }

        private fun network(id: Int): Network = Network::class.java
            .getDeclaredConstructor(Int::class.javaPrimitiveType)
            .newInstance(id) as Network
    }
}
