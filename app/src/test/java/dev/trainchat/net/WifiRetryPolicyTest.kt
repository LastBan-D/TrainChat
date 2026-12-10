package dev.trainchat.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRetryPolicyTest {

    @Test
    fun `unavailable network gives up after consecutive limit`() {
        assertFalse(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.NETWORK_UNAVAILABLE, 1))
        assertTrue(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.NETWORK_UNAVAILABLE, 2))
        assertTrue(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.NETWORK_UNAVAILABLE, 10))
    }

    @Test
    fun `other transient wifi errors are retried indefinitely`() {
        assertFalse(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.WIFI_OFF, 100))
        assertFalse(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.LOCATION_OFF, 100))
        assertFalse(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.OTHER, 100))
    }

    @Test
    fun `non transient errors are handled by their own branch`() {
        assertFalse(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.PERMISSION, 100))
        assertFalse(WifiRetryPolicy.shouldGiveUp(WifiErrorKind.INVALID_CONFIG, 100))
    }
}
