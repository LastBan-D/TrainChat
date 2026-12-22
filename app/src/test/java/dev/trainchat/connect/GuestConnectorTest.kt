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
    fun `establishment failures keep counting until a session is usable`() = runBlocking {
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
                1, 2, 3 -> throw IllegalStateException("session failed before Connected")
                4 -> {
                    onEstablished()
                    null
                }
                5 -> throw IllegalStateException("session failed after a previous success")
                else -> CloseReason.RoomClosed
            }
        }
        connector.run(payload, manualHost = "127.0.0.1", lifecycle = lifecycle)
        assertEquals(listOf(1, 2, 3, 1), delays)
        assertEquals(6, attempts)
        assertTrue(failures.isEmpty())
        assertEquals(listOf(CloseReason.RoomClosed), closed)
    }

    private class FakeLink : Link {
        override val incoming: Flow<ByteArray> = emptyFlow()
        override suspend fun send(payload: ByteArray) = Unit
        override suspend fun close() = Unit
    }
}
