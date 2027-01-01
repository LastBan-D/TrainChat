package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.net.BleUnavailable
import dev.trainchat.net.RoomListener
import dev.trainchat.transport.Link
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleHostTest {
    private class Fixture(private val available: Boolean) :
        RoomListener,
        HostServer.Lifecycle {
        var published: PairingPayload? = null
        var selector: String? = null
        var failure: Throwable? = null
        var closed = false
        val statuses = mutableListOf<ConnectionStatus>()

        override fun isCurrent() = published == null
        override fun status(status: ConnectionStatus) {
            statuses.add(status)
        }

        override fun server(server: RoomListener) = Unit
        override fun room(payload: PairingPayload) {
            published = payload
        }

        override fun fail(error: Throwable) {
            failure = error
        }

        override suspend fun onPeer(link: Link, psk: ByteArray, onHandshakeFinished: () -> Unit) = error("Unexpected peer")
        override suspend fun start(room: String) {
            if (!available) throw BleUnavailable()
            selector = room
        }

        override suspend fun accept(): Link = error("Unexpected accept")
        override fun address(link: Link): String? = null
        override fun close() {
            closed = true
        }
    }

    @Test
    fun restoreKeepsRoomKeyAndDiscardsNetworkCredentials() = runBlocking {
        val fixture = Fixture(true)
        val old = PairingPayload(12345, Base64.getEncoder().encodeToString(ByteArray(32)), "room", "legacy", "old-pass", "192.168.1.1")
        HostServer(this, "host", { fixture }, mutableSetOf(), PreAuthLimiter()) { "" }.run(old, fixture)
        val published = requireNotNull(fixture.published)
        assertEquals(RoomId.signingIdOfPsk(old.psk()), fixture.selector)
        assertEquals(RoomId.of(old), RoomId.of(published))
        assertFalse(published.hasWifi)
        assertNull(published.hostAddress)
        assertEquals(listOf(ConnectionStatus.StartingBle, ConnectionStatus.Hosting), fixture.statuses)
        assertTrue(fixture.closed)
    }

    @Test
    fun advertisingFailureClosesListenerBeforeAnyCodeIsPublished() = runBlocking {
        val fixture = Fixture(false)
        HostServer(this, "host", { fixture }, mutableSetOf(), PreAuthLimiter()) { "" }.run(null, fixture)
        assertTrue(fixture.failure is BleUnavailable)
        assertNull(fixture.published)
        assertTrue(fixture.closed)
    }
}
