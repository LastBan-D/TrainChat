package dev.trainchat.connect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.WifiConnector
import dev.trainchat.net.WifiSetupException
import dev.trainchat.proto.CloseReason
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import java.util.Base64
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GuestConnectorTest {
    @Test
    fun `establishment failures keep counting until a session is usable`() = kotlinx.coroutines.test.runTest {
        val times = mutableListOf<Long>()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val delays = mutableListOf<Int>()
        val backoff = object : BackoffPolicy() {
            override fun delayFor(attempt: Int): Duration {
                delays += attempt
                return Duration.ZERO
            }
        }
        var attempts = 0
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff,
            openLink = { _, _, _ ->
                times += testScheduler.currentTime
                attempts++
                FakeLink()
            },
        )
        val payload = PairingPayload(
            port = 8988,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            displayName = "Host",
            hostAddress = "127.0.0.1",
        )
        val failures = mutableListOf<Throwable>()
        val closed = mutableListOf<CloseReason>()
        val lifecycle = object : GuestConnector.Lifecycle {
            var current = true
            override fun isCurrent(): Boolean = current
            override fun status(status: ConnectionStatus) = Unit
            override fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean = false
            override fun onClosed(reason: CloseReason) {
                closed += reason
                current = false
            }

            override fun closeChannel() = Unit
            override fun fail(error: Throwable) {
                failures += error
                current = false
            }

            override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? = when (attempts) {
                in 1..20 -> throw IllegalStateException("session failed before Connected")
                21 -> {
                    onEstablished()
                    null
                }
                22 -> throw IllegalStateException("session failed after a previous success")
                else -> CloseReason.RoomClosed
            }
        }
        connector.run(payload, manualHost = "127.0.0.1", lifecycle = lifecycle)
        assertEquals((1..20).toList() + 1, delays)
        assertEquals(0L, times[9] - times[8])
        assertEquals(15_000L, times[10] - times[9])
        assertEquals(15_000L, times[19] - times[18])
        assertEquals(30_000L, times[20] - times[19])
        assertEquals(23, attempts)
        assertTrue(failures.isEmpty())
        assertEquals(listOf(CloseReason.RoomClosed), closed)
    }

    @Test
    fun `forgotten payload address is retried before UDP discovery`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val delays = mutableListOf<Int>()
        val backoff = object : BackoffPolicy() {
            override fun delayFor(attempt: Int): Duration {
                delays += attempt
                return Duration.ZERO
            }
        }
        var attempts = 0
        val targets = mutableListOf<String>()
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff,
            openLink = { address, _, _ ->
                attempts++
                targets += address
                FakeLink()
            },
        )
        val payload = PairingPayload(
            port = 8988,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            displayName = "Host",
            hostAddress = "127.0.0.1",
        )
        val closed = mutableListOf<CloseReason>()
        val lifecycle = object : GuestConnector.Lifecycle {
            var current = true
            override fun isCurrent(): Boolean = current
            override fun status(status: ConnectionStatus) = Unit
            override fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean = false
            override fun onClosed(reason: CloseReason) {
                closed += reason
                current = false
            }

            override fun closeChannel() = Unit
            override fun fail(error: Throwable) {
                current = false
            }

            override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? = when (attempts) {
                1, 2, 3 -> throw IllegalStateException("session failed before Connected")
                4 -> {
                    onEstablished()
                    null
                }
                else -> CloseReason.RoomClosed
            }
        }
        // Without a manual host, the third failure forgets the address; the
        // next attempt must reuse the payload address instead of relying on
        // UDP discovery, which may never answer on some networks.
        connector.run(payload, manualHost = null, lifecycle = lifecycle)
        assertEquals(5, attempts)
        assertEquals(List(5) { "127.0.0.1" }, targets)
        assertEquals(listOf(1, 2, 3), delays)
        assertEquals(listOf(CloseReason.RoomClosed), closed)
    }

    @Test
    fun `payload rounds alternate with UDP discovery rounds`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backoff = object : BackoffPolicy() {
            override fun delayFor(attempt: Int): Duration = Duration.ZERO
        }
        var attempts = 0
        var discoveryCalls = 0
        val targets = mutableListOf<String>()
        val connector = GuestConnector(
            wifiConnector = WifiConnector(context),
            backoff = backoff,
            openLink = { address, _, _ ->
                attempts++
                targets += address
                FakeLink()
            },
            discover = { _, _, _ ->
                discoveryCalls++
                throw java.io.IOException("temporary UDP failure")
            },
        )
        val payload = PairingPayload(
            port = 8988,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            displayName = "Host",
            hostAddress = "127.0.0.1",
        )
        val closed = mutableListOf<CloseReason>()
        val lifecycle = object : GuestConnector.Lifecycle {
            var current = true
            override fun isCurrent(): Boolean = current
            override fun status(status: ConnectionStatus) = Unit
            override fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean = false
            override fun onClosed(reason: CloseReason) {
                closed += reason
                current = false
            }

            override fun closeChannel() = Unit
            override fun fail(error: Throwable) {
                current = false
            }

            override suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason? = when (attempts) {
                1, 2, 3, 4, 5, 6 -> throw IllegalStateException("session failed before Connected")
                7 -> {
                    onEstablished()
                    null
                }
                else -> CloseReason.RoomClosed
            }
        }
        // Attempts 1-3 fail on the QR address, 4-6 are the payload retry
        // round, then one discovery round (stubbed to miss), then attempt 7
        // goes back to the payload address and establishes the session.
        connector.run(payload, manualHost = null, lifecycle = lifecycle)
        assertEquals(8, attempts)
        assertEquals(1, discoveryCalls)
        assertEquals(List(8) { "127.0.0.1" }, targets)
        assertEquals(listOf(CloseReason.RoomClosed), closed)
    }

    private class FakeLink : Link {
        override val incoming: Flow<ByteArray> = emptyFlow()
        override suspend fun send(payload: ByteArray) = Unit
        override suspend fun close() = Unit
    }
}
