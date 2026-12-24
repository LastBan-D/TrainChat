package dev.trainchat.net

import android.Manifest
import android.content.ContextWrapper
import android.net.wifi.WifiManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Covers Wi-Fi/hotspot preconditions and error classification on Robolectric. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WifiNetworkCoverageTest {
    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `connector rejects missing nearby wifi permission`() = runBlocking {
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val error = runCatching { WifiConnector(context).connect("Room", "password") }.exceptionOrNull()
        assertTrue("permission error must be WifiSetupException", error is WifiSetupException)
        assertEquals(WifiErrorKind.PERMISSION, (error as WifiSetupException).kind)
    }

    @Test
    fun `connector rejects disabled wifi`() = runBlocking {
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        @Suppress("DEPRECATION")
        context.getSystemService(WifiManager::class.java).isWifiEnabled = false
        val error = runCatching { WifiConnector(context).connect("Room", "password") }.exceptionOrNull()
        assertTrue("wifi-off error must be WifiSetupException", error is WifiSetupException)
        assertEquals(WifiErrorKind.WIFI_OFF, (error as WifiSetupException).kind)
    }

    @Test
    fun `hotspot rejects missing nearby wifi permission`() = runBlocking {
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val error = runCatching { WifiHotspotController(context).start() }.exceptionOrNull()
        assertTrue("permission error must be WifiSetupException", error is WifiSetupException)
        assertEquals(WifiErrorKind.PERMISSION, (error as WifiSetupException).kind)
    }

    @Test
    fun `hotspot stop and connector release tolerate no active reservation`() {
        val hotspot = WifiHotspotController(context)
        hotspot.stop()
        hotspot.stop()

        val connector = WifiConnector(context)
        connector.release()
        connector.release()
    }
}
