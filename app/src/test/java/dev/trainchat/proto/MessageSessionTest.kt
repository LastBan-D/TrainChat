package dev.trainchat.proto

import dev.trainchat.transport.FakeLinkPair
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Рукопожатие двух «телефонов» целиком: Hello → проверка версии → Ready,
 * плюс автоматический ответ на Ping и таймаут при молчании собеседника.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageSessionTest {

    @Test
    fun `both sides reach ready and learn each other`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(MessageSessionState.Ready, guest.state.value)
        assertEquals("Galaxy S23", host.peer.value?.name)
        assertEquals("Pixel 7", guest.peer.value?.name)
        assertEquals(Role.GUEST, host.peer.value?.role)
    }

    @Test
    fun `incompatible protocol version is rejected`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()

        pair.b.send(
            MessageCodec.encode(
                Hello(protocolVersion = 999, role = Role.GUEST, deviceName = "Ancient"),
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `silent peer leads to handshake timeout`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            handshakeTimeout = 2.seconds,
        )

        session.start()
        runCurrent()

        advanceTimeBy(3_000)
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `bye marks session as closed by peer`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        guest.send(Bye(reason = "room_closed"))
        runCurrent()

        assertEquals(MessageSessionState.Closed, host.state.value)
        assertNotNull(host.peerClosed.value)
        assertEquals("room_closed", host.peerClosed.value)
    }

    @Test
    fun `ping is answered with pong and timestamps`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            clock = { 1_234L },
        )

        session.start()
        runCurrent()
        // Собеседник молчит, но Ping обрабатывается уже во время рукопожатия.
        assertEquals(MessageSessionState.Handshaking, session.state.value)

        pair.b.send(MessageCodec.encode(Ping(nonce = 7L, sentAtNanos = 100L)))
        runCurrent()

        val pong = withTimeout(1_000) {
            pair.b.incoming.map { MessageCodec.decode(it) }.first { it is Pong }
        } as Pong

        assertEquals(7L, pong.nonce)
        assertEquals(1_234L, pong.receivedAtNanos)
        assertEquals(1_234L, pong.sentAtNanos)
    }
}
