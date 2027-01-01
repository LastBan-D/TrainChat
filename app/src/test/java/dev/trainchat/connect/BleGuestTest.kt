package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.BleUnavailable
import dev.trainchat.proto.CloseReason
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class BleGuestTest {
    private val payload = PairingPayload(12345, Base64.getEncoder().encodeToString(ByteArray(32)), "room")

    @Test
    fun missingRadioOrPermissionStopsDiscovery() = runBlocking {
        for (failure in listOf(SecurityException(), BleUnavailable())) {
            var attempts = 0
            var reported: Throwable? = null
            val guest = GuestConnector(BackoffPolicy()) {
                attempts++
                throw failure
            }
            guest.run(
                payload,
                object : GuestConnector.Lifecycle {
                    override fun isCurrent() = attempts < 2
                    override fun status(status: ConnectionStatus) = Unit
                    override fun onClosed(reason: CloseReason) = error("No session")
                    override fun closeChannel() = error("No channel")
                    override fun fail(error: Throwable) {
                        reported = error
                    }

                    override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? = error("No link")
                },
            )
            assertEquals(1, attempts)
            assertSame(failure, reported)
        }
    }
}
