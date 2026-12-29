package dev.trainchat.net

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiSsid
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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

/** Wi-Fi connector and hotspot cancellation/precondition branches. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [
        WifiBranchCoverageTest.ScriptedWifiManager::class,
        WifiBranchCoverageTest.ScriptedReservation::class,
        WifiNetworkExtraCoverageTest.DeferredConnectivityShadow::class,
    ],
)
class WifiNetworkExtraCoverageTest {
    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        @Suppress("DEPRECATION")
        context.getSystemService(WifiManager::class.java).isWifiEnabled = true
        WifiBranchCoverageTest.ScriptedWifiManager.behavior = {}
        WifiBranchCoverageTest.ScriptedReservation.configuration = SoftApConfiguration.Builder()
            .setWifiSsid(WifiSsid.fromBytes("TrainChat-Test".toByteArray(Charsets.UTF_8)))
            .setPassphrase("password123", SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            .build()
        DeferredConnectivityShadow.reset()
    }

    @After
    fun tearDown() {
        WifiBranchCoverageTest.ScriptedWifiManager.behavior = {}
        WifiBranchCoverageTest.ScriptedReservation.configuration = SoftApConfiguration.Builder().build()
        DeferredConnectivityShadow.reset()
    }

    private fun network(id: Int): Network = Network::class.java
        .getDeclaredConstructor(Int::class.javaPrimitiveType)
        .newInstance(id) as Network

    private fun contextWithoutNetworkServices(): Context = object : ContextWrapper(context) {
        override fun getApplicationContext(): Context = this

        override fun getSystemService(name: String): Any? = when (name) {
            Context.WIFI_SERVICE, Context.CONNECTIVITY_SERVICE -> null
            else -> super.getSystemService(name)
        }
    }

    @Test
    fun `missing system services fail hotspot and connector with descriptive errors`() {
        val noServices = contextWithoutNetworkServices()

        val hotspotError = assertThrows(WifiSetupException::class.java) {
            runBlocking { WifiHotspotController(noServices).start() }
        }
        assertEquals(WifiErrorKind.OTHER, hotspotError.kind)
        assertEquals("Wi-Fi менеджер недоступен на этом устройстве", hotspotError.message)

        val connectorError = assertThrows(WifiSetupException::class.java) {
            runBlocking { WifiConnector(noServices).connect("Room", "password123") }
        }
        assertEquals(WifiErrorKind.OTHER, connectorError.kind)
        assertEquals("ConnectivityManager недоступен", connectorError.message)

        assertNull(WifiConnector(noServices).gateway(network(1)))
    }

    @Test
    fun `invalid passphrase configuration maps to invalid config wifi error`() {
        val error = assertThrows(WifiSetupException::class.java) {
            runBlocking { WifiConnector(context).connect("Room", "пароль123") }
        }
        assertEquals(WifiErrorKind.INVALID_CONFIG, error.kind)
        assertEquals("Некорректные SSID или пароль Wi-Fi", error.message)
    }

    @Test
    fun `cancelled hotspot callbacks do not resume and clean up reservation`() = runTest {
        var callback: WifiManager.LocalOnlyHotspotCallback? = null
        WifiBranchCoverageTest.ScriptedWifiManager.behavior = { callback = it }
        val deferred = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            WifiHotspotController(context).start()
        }
        val pending = checkNotNull(callback)
        deferred.cancel()
        runCurrent()

        val reservation = WifiManager.LocalOnlyHotspotReservation::class.java
            .getDeclaredConstructor()
            .newInstance()
        pending.onStarted(reservation)
        pending.onStopped()
        pending.onFailed(WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC)

        assertTrue(deferred.isCancelled)
    }

    @Test
    fun `cancelled network request ignores late callback events`() = runTest {
        val connector = WifiConnector(context)
        val deferred = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            connector.connect("Room", "password123")
        }
        val callback = checkNotNull(DeferredConnectivityShadow.lastCallback)
        deferred.cancel()
        runCurrent()
        deferred.join()
        assertTrue("cancellation must release the callback", DeferredConnectivityShadow.unregistered >= 1)

        val network = network(7)
        callback.onAvailable(network)
        assertFalse(connector.isAvailable(network))
        val next = backgroundScope.async(start = CoroutineStart.UNDISPATCHED) {
            connector.connect("Next", "password456")
        }
        val newer = network(8)
        checkNotNull(DeferredConnectivityShadow.lastCallback).onAvailable(newer)
        next.await()
        callback.onAvailable(network)
        callback.onUnavailable()
        callback.onLost(newer)
        assertFalse(connector.isAvailable(network))
        assertTrue(connector.isAvailable(newer))
        connector.release()
    }

    @Implements(ConnectivityManager::class)
    class DeferredConnectivityShadow : org.robolectric.shadows.ShadowConnectivityManager() {
        companion object {
            var lastCallback: ConnectivityManager.NetworkCallback? = null
            var unregistered: Int = 0

            fun reset() {
                lastCallback = null
                unregistered = 0
            }
        }

        @Implementation
        protected override fun requestNetwork(
            request: NetworkRequest,
            callback: ConnectivityManager.NetworkCallback,
            timeoutMs: Int,
        ) {
            lastCallback = callback
        }

        @Implementation
        protected override fun unregisterNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            unregistered++
        }
    }
}
