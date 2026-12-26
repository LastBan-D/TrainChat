package dev.trainchat.net

import android.Manifest
import android.content.ContextWrapper
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiSsid
import android.os.Handler
import androidx.test.core.app.ApplicationProvider
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [
        WifiBranchCoverageTest.ScriptedWifiManager::class,
        WifiBranchCoverageTest.ScriptedConnectivityManager::class,
        WifiBranchCoverageTest.ScriptedReservation::class,
    ],
)
class WifiBranchCoverageTest {

    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        ScriptedWifiManager.behavior = { callback ->
            val reservation = WifiManager.LocalOnlyHotspotReservation::class.java
                .getDeclaredConstructor().newInstance()
            callback.onStarted(reservation)
        }
        ScriptedReservation.configuration = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            SoftApConfiguration.Builder()
                .setWifiSsid(WifiSsid.fromBytes("TrainChat-Test".toByteArray(Charsets.UTF_8)))
                .setPassphrase("password123", SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
                .build()
        } else {
            SoftApConfiguration.Builder().build()
        }
        ScriptedConnectivityManager.requestError = null
        @Suppress("DEPRECATION")
        context.getSystemService(WifiManager::class.java).isWifiEnabled = true
    }

    @After
    fun tearDown() {
        ScriptedWifiManager.behavior = {}
        ScriptedReservation.configuration = SoftApConfiguration.Builder().build()
        ScriptedConnectivityManager.requestError = null
    }

    @Test
    fun `hotspot start returns credentials and is idempotent while reservation is active`() = runBlocking(Dispatchers.Default) {
        val controller = WifiHotspotController(context)
        val first = controller.start()
        assertEquals("TrainChat-Test", first.ssid)
        assertEquals("password123", first.passphrase)
        assertEquals(first, controller.start())
        controller.stop()
        controller.stop()
    }

    @Test
    fun `hotspot start reports failure when system stops the access point`() {
        ScriptedWifiManager.behavior = { it.onStopped() }
        val error = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
        assertEquals(WifiErrorKind.OTHER, error.kind)
    }

    @Test
    fun `hotspot start reports failure when system callback fails`() {
        ScriptedWifiManager.behavior = { it.onFailed(WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC) }
        val error = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
        assertEquals(WifiErrorKind.OTHER, error.kind)
    }

    @Test
    fun `hotspot start rejects blank ssid and blank passphrase`() {
        ScriptedReservation.configuration = SoftApConfiguration.Builder()
            .setWifiSsid(WifiSsid.fromBytes(ByteArray(0)))
            .setPassphrase("password123", SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            .build()
        assertThrows(WifiSetupException::class.java) { runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() } }

        ScriptedReservation.configuration = SoftApConfiguration.Builder()
            .setWifiSsid(WifiSsid.fromBytes("TrainChat-Test".toByteArray(Charsets.UTF_8)))
            .build()
        assertThrows(WifiSetupException::class.java) { runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() } }
    }

    @Test
    fun `hotspot start rejects configuration without ssid`() {
        ScriptedReservation.configuration = SoftApConfiguration.Builder()
            .setPassphrase("password123", SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            .build()
        assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
    }

    @Test
    fun `hotspot start cancels cleanly when callback never arrives`() = runTest {
        ScriptedWifiManager.behavior = {}
        val failure = runCatching {
            withTimeout(50) { WifiHotspotController(context).start() }
        }.exceptionOrNull()
        assertTrue("expected timeout cancellation, got $failure", failure is TimeoutCancellationException)
    }

    @Test
    fun `hotspot start maps SecurityException to permission failure and other throws to other`() {
        ScriptedWifiManager.behavior = { throw SecurityException("denied") }
        val denied = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
        assertEquals(WifiErrorKind.PERMISSION, denied.kind)

        ScriptedWifiManager.behavior = { throw IllegalStateException("driver crashed") }
        val other = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
        assertEquals(WifiErrorKind.OTHER, other.kind)
    }

    @Test
    @Config(sdk = [31], shadows = [ScriptedWifiManager::class, ScriptedConnectivityManager::class, ScriptedReservation::class])
    fun `hotspot and connector reject disabled location on android 12`() {
        shadowOf(context).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        val location = context.getSystemService(LocationManager::class.java)
        shadowOf(location).setLocationEnabled(false)
        assertFalse(location.isLocationEnabled)

        val hotspotError = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
        assertEquals(WifiErrorKind.LOCATION_OFF, hotspotError.kind)

        val connectorError = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiConnector(context).connect("Room", "password123") }
        }
        assertEquals(WifiErrorKind.LOCATION_OFF, connectorError.kind)
    }

    @Test
    @Config(sdk = [31], shadows = [ScriptedWifiManager::class, ScriptedConnectivityManager::class, ScriptedReservation::class])
    fun `hotspot and connector reject missing location permissions on android 12`() {
        shadowOf(context).denyPermissions(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        val hotspotError = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiHotspotController(context).start() }
        }
        assertEquals(WifiErrorKind.PERMISSION, hotspotError.kind)

        val connectorError = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiConnector(context).connect("Room", "password123") }
        }
        assertEquals(WifiErrorKind.PERMISSION, connectorError.kind)
    }

    @Test
    fun `connector resumes when network becomes available and tracks availability`() = runBlocking {
        val connector = WifiConnector(context)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { connector.connect("Room", "password123") }
        val callback = registeredCallback()
        val network = network(7)
        callback.onAvailable(network)

        assertEquals(network, withTimeout(5_000) { pending.await() })
        assertTrue(connector.isAvailable(network))
        assertFalse(connector.isAvailable(network(8)))
        callback.onLost(network(8))
        assertTrue(connector.isAvailable(network))
        callback.onLost(network)
        assertFalse(connector.isAvailable(network))
        connector.release()
    }

    @Test
    fun `connector maps onUnavailable to network unavailable failure`() = runBlocking {
        val connector = WifiConnector(context)
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { connector.connect("Room", "password123") }
        }
        val callback = registeredCallback()
        callback.onUnavailable()

        val error = withTimeout(5_000) { pending.await() }.exceptionOrNull()
        assertTrue(error is WifiSetupException)
        assertEquals(WifiErrorKind.NETWORK_UNAVAILABLE, (error as WifiSetupException).kind)
        assertFalse(connector.isAvailable(network(7)))
        connector.release()
    }

    @Test
    fun `connector maps requestNetwork SecurityException and generic failure`() {
        ScriptedConnectivityManager.requestError = SecurityException("denied")
        val denied = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiConnector(context).connect("Room", "password123") }
        }
        assertEquals(WifiErrorKind.PERMISSION, denied.kind)

        ScriptedConnectivityManager.requestError = IllegalStateException("no supplicant")
        val other = assertThrows(WifiSetupException::class.java) {
            runBlocking(Dispatchers.Default) { WifiConnector(context).connect("Room", "password123") }
        }
        assertEquals(WifiErrorKind.OTHER, other.kind)
    }

    @Test
    fun `connector gateway reads default ipv4 route or falls back to dhcp server`() {
        val connector = WifiConnector(context)
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = network(11)
        assertNull(connector.gateway(network))

        val dhcp = LinkProperties().apply { dhcpServerAddress = Inet4Address.getByName("192.168.49.1") as Inet4Address }
        shadowOf(manager).setLinkProperties(network, dhcp)
        assertEquals("192.168.49.1", connector.gateway(network))

        val gateway = Inet4Address.getByName("10.0.0.1") as Inet4Address
        val route = android.net.RouteInfo::class.java
            .getDeclaredConstructor(IpPrefix::class.java, InetAddress::class.java)
            .newInstance(IpPrefix(Inet4Address.getByName("0.0.0.0"), 0), gateway)
        val routed = LinkProperties().apply {
            addRoute(route as android.net.RouteInfo)
            dhcpServerAddress = Inet4Address.getByName("192.168.49.1") as Inet4Address
        }
        shadowOf(manager).setLinkProperties(network, routed)
        assertEquals("10.0.0.1", connector.gateway(network))
    }

    @Test
    fun `connector release unregisters callback and clears availability`() = runBlocking {
        val connector = WifiConnector(context)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { connector.connect("Room", "password123") }
        val callback = registeredCallback()
        val network = network(9)
        callback.onAvailable(network)
        assertEquals(network, withTimeout(5_000) { pending.await() })
        assertTrue(connector.isAvailable(network))

        connector.release()
        assertFalse(connector.isAvailable(network))
    }

    private fun network(id: Int): Network = Network::class.java
        .getDeclaredConstructor(Int::class.javaPrimitiveType)
        .newInstance(id) as Network

    private fun registeredCallback(): ConnectivityManager.NetworkCallback {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return shadowOf(manager).networkCallbacks.firstOrNull()
            ?: error("requestNetwork did not register a callback")
    }

    @Implements(WifiManager::class)
    class ScriptedWifiManager : org.robolectric.shadows.ShadowWifiManager() {
        companion object {
            var behavior: (WifiManager.LocalOnlyHotspotCallback) -> Unit = {}
        }

        @Implementation
        fun startLocalOnlyHotspot(callback: WifiManager.LocalOnlyHotspotCallback, handler: Handler?) {
            behavior(callback)
        }
    }

    @Implements(ConnectivityManager::class)
    class ScriptedConnectivityManager : org.robolectric.shadows.ShadowConnectivityManager() {
        companion object {
            var requestError: Throwable? = null
        }

        @Implementation
        protected override fun requestNetwork(
            request: NetworkRequest,
            callback: ConnectivityManager.NetworkCallback,
            timeoutMs: Int,
        ) {
            requestError?.let { throw it }
            super.requestNetwork(request, callback, timeoutMs)
        }
    }

    @Implements(WifiManager.LocalOnlyHotspotReservation::class)
    class ScriptedReservation {
        companion object {
            var configuration: SoftApConfiguration = SoftApConfiguration.Builder().build()
        }

        @Implementation
        fun getSoftApConfiguration(): SoftApConfiguration = configuration

        @Implementation
        fun close() = Unit
    }
}
