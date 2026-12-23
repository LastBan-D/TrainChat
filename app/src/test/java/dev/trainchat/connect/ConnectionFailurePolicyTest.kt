package dev.trainchat.connect

import dev.trainchat.net.WifiErrorKind
import dev.trainchat.net.WifiSetupException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionFailurePolicyTest {
    @Test
    fun `failure classification is stable for connection and permission errors`() {
        assertEquals(
            ConnectionFailureKind.PERMISSION,
            ConnectionFailurePolicy.classify(WifiSetupException("denied", kind = WifiErrorKind.PERMISSION)),
        )
        assertEquals(
            ConnectionFailureKind.HANDSHAKE,
            ConnectionFailurePolicy.classify(ConnectionRejectedException("bad pairing")),
        )
        assertEquals(
            ConnectionFailureKind.HANDSHAKE,
            ConnectionFailurePolicy.classify(ProtocolHandshakeTimeoutException(java.io.IOException("timeout"))),
        )
        assertEquals(ConnectionFailureKind.OTHER, ConnectionFailurePolicy.classify(IllegalStateException("unexpected")))
    }

    @Test
    fun `wifi retry policy separates transient loss from user action`() {
        assertTrue(
            ConnectionFailurePolicy.isTransientWifiError(
                WifiSetupException("offline", kind = WifiErrorKind.WIFI_OFF),
            ),
        )
        assertFalse(
            ConnectionFailurePolicy.isTransientWifiError(
                WifiSetupException("permission", kind = WifiErrorKind.PERMISSION),
            ),
        )
    }
}
