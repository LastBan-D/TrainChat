package dev.trainchat.connect

import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.proto.Bye
import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.transport.FakeLinkPair
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionHandshakeTest {

    @Test
    fun `immediate rejection survives a late hello observer`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val host = MessageSession(pair.a, DeviceInfo(Role.HOST, "Host"), backgroundScope, workDispatcher = dispatcher)
        val guest = MessageSession(pair.b, DeviceInfo(Role.GUEST, "Guest"), backgroundScope, workDispatcher = dispatcher)
        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, guest.state.value)
        host.send(Bye(reason = CloseReason.JoinRejected))
        runCurrent()
        assertEquals(MessageSessionState.Closed, guest.state.value)

        val handshake = SessionHandshake(backgroundScope, SoftwareDeviceIdentity)
        val before = testScheduler.currentTime
        val error = runCatching { handshake.awaitHello(guest) }.exceptionOrNull()
        assertEquals(CloseReason.JoinRejected, (error as? PeerClosedException)?.reason)
        assertEquals(before, testScheduler.currentTime)
    }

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
