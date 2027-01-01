package dev.trainchat.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionFailurePolicyTest {
    @Test
    fun `failure classification is stable for connection and permission errors`() {
        assertEquals(
            ConnectionFailureKind.PERMISSION,
            ConnectionFailurePolicy.classify(SecurityException()),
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
}
