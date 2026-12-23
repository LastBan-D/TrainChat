package dev.trainchat.connect

import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Role
import dev.trainchat.transport.FakeLinkPair
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionHandshakeTest {

    @Test
    fun `eof after ecdh before hello is retried as transient handshake timeout`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val psk = ByteArray(32) { it.toByte() }
        val hostChannel = SecureChannel(
            raw = pair.a,
            psk = psk.copyOf(),
            role = Role.HOST,
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guestChannel = SecureChannel(
            raw = pair.b,
            psk = psk.copyOf(),
            role = Role.GUEST,
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val hostJob = launch { hostChannel.handshake() }
        runCurrent()

        var failure: Throwable? = null
        val handshake = SessionHandshake(backgroundScope, SoftwareDeviceIdentity)
        val guestJob = launch {
            try {
                handshake.open(guestChannel, pair.b, psk) {
                    DeviceInfo(role = Role.GUEST, name = "Guest", id = "guest")
                }
            } catch (error: Throwable) {
                failure = error
            }
        }
        runCurrent()
        hostJob.join()
        // Канал установлен, но хост закрыл сокет до Hello (нет MessageSession).
        pair.simulateDisconnect()
        runCurrent()
        guestJob.join()

        assertNotNull("гость должен получить ошибку рукопожатия", failure)
        assertTrue(
            "EOF до Hello должен быть временным ProtocolHandshakeTimeoutException, а не ConnectionRejectedException",
            failure is ProtocolHandshakeTimeoutException,
        )
        assertTrue(failure !is ConnectionRejectedException)
    }
}
