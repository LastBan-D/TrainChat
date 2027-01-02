package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.proto.CloseReason
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BleReconnectTest {
    private val payload = PairingPayload(12345, Base64.getEncoder().encodeToString(ByteArray(32)), "room")
    private val link = object : Link {
        override val incoming = emptyFlow<ByteArray>()
        override suspend fun send(payload: ByteArray) = Unit
        override suspend fun close() = Unit
    }

    private class Session : GuestConnector.Lifecycle {
        var current = true
        var releases = 0
        var failure: Throwable? = null
        var closed: CloseReason? = null
        var connected: () -> CloseReason? = { CloseReason.RoomClosed }
        val statuses = mutableListOf<ConnectionStatus>()

        override fun isCurrent() = current
        override fun status(status: ConnectionStatus) {
            statuses.add(status)
        }

        override fun onClosed(reason: CloseReason) {
            closed = reason
        }

        override fun closeChannel() {
            releases++
        }

        override fun fail(error: Throwable) {
            failure = error
        }

        override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? {
            onEstablished()
            return connected()
        }
    }

    @Test
    fun repeatedDiscoveryMissesBackOffAndRecover() = runTest {
        val session = Session()
        var attempts = 0
        GuestConnector(BackoffPolicy()) {
            assertSame(payload, it)
            if (++attempts <= 20) throw IOException("Discovery timeout")
            link
        }.run(payload, session)
        assertEquals(20, session.releases)
        assertEquals(21, session.statuses.count { it == ConnectionStatus.Searching })
        assertEquals(20, session.statuses.count { it == ConnectionStatus.Reconnecting })
        assertEquals(CloseReason.RoomClosed, session.closed)
        assertNull(session.failure)
    }

    @Test
    fun approvalTimeoutRetriesButExplicitClosureStopsDiscovery() = runTest {
        val session = Session()
        var attempts = 0
        session.connected = {
            when (++attempts) {
                1 -> throw PeerClosedException(CloseReason.ApprovalTimeout)
                2 -> CloseReason.ApprovalTimeout
                3 -> null
                else -> throw PeerClosedException(CloseReason.RoomClosed)
            }
        }
        GuestConnector(BackoffPolicy()) { link }.run(payload, session)
        assertEquals(4, attempts)
        assertEquals(CloseReason.RoomClosed, session.closed)
        assertNull(session.failure)
    }

    @Test
    fun staleAttemptCannotCloseAReplacementSession() = runTest {
        for (error in listOf(null, IOException(), ConnectionRejectedException("rejected"), PeerClosedException(CloseReason.RoomClosed))) {
            val session = Session()
            session.connected = {
                session.current = false
                if (error != null) throw error
                CloseReason.RoomClosed
            }
            GuestConnector(BackoffPolicy()) { link }.run(payload, session)
            assertNull(session.closed)
            assertNull(session.failure)
            assertEquals(0, session.releases)
        }
    }

    @Test
    fun cancellationPropagatesWithoutRecordingFailure() = runTest {
        val session = Session()
        val result = runCatching {
            GuestConnector(BackoffPolicy()) { throw CancellationException() }.run(payload, session)
        }
        assertTrue(result.exceptionOrNull() is CancellationException)
        assertNull(session.failure)
        assertEquals(0, session.releases)
    }
}
