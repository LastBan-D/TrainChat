package dev.trainchat.net

import android.Manifest
import org.junit.Assert.assertArrayEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class WifiPermissionsTest {

    @Test
    @Config(sdk = [34])
    fun `android 13 plus asks for nearby wifi`() {
        assertArrayEquals(
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES),
            WifiPermissions.required(),
        )
    }

    @Test
    @Config(sdk = [31])
    fun `android 12 asks for coarse and fine location`() {
        assertArrayEquals(
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ),
            WifiPermissions.required(),
        )
    }
}
