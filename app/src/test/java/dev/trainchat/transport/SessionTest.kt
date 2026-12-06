package dev.trainchat.transport

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Сессия поверх двух «виртуальных телефонов»: проверяем доставку, heartbeat,
 * обрыв и переподключение без единого устройства.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionTest {

    @Test
    fun `delivers frames after connect`() = runTest {
        val pair = FakeLinkPair.create()
        val session = Session(
            connector = { pair.a },
            scope = backgroundScope,
            config = SessionConfig(keepalive = KeepalivePolicy.Disabled),
        )

        session.start()
        runCurrent()
        assertEquals(SessionState.Connected, session.state.value)

        pair.b.send("hello".toByteArray())
        val received = withTimeout(1_000) { session.incoming.first() }
        assertArrayEquals("hello".toByteArray(), received)

        session.send("reply".toByteArray())
        val reply = withTimeout(1_000) { pair.b.incoming.first() }
        assertArrayEquals("reply".toByteArray(), reply)

        session.close()
    }

    @Test
    fun `reconnects after link loss`() = runTest {
        val first = FakeLinkPair.create()
        val second = FakeLinkPair.create()
        var attempts = 0

        val session = Session(
            connector = {
                attempts++
                if (attempts == 1) first.a else second.a
            },
            scope = backgroundScope,
            config = SessionConfig(keepalive = KeepalivePolicy.Disabled),
        )

        session.start()
        runCurrent()
        assertEquals(SessionState.Connected, session.state.value)

        first.simulateDisconnect()
        runCurrent()
        assertEquals(SessionState.Reconnecting, session.state.value)

        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(SessionState.Connected, session.state.value)
        assertEquals(2, attempts)

        second.b.send("after reconnect".toByteArray())
        val frame = withTimeout(1_000) { session.incoming.first() }
        assertArrayEquals("after reconnect".toByteArray(), frame)

        session.close()
    }

    @Test
    fun `heartbeat follows playback interval`() = runTest {
        val pair = FakeLinkPair.create()
        val session = Session(
            connector = { pair.a },
            scope = backgroundScope,
            config = SessionConfig(
                keepalive = KeepalivePolicy(
                    playback = 2.seconds,
                    chat = 10.seconds,
                    idle = 60.seconds,
                ),
            ),
        )

        session.setActivity(Activity.Playback)
        session.start()
        runCurrent()

        advanceTimeBy(2_500)
        runCurrent()

        val heartbeat = withTimeout(1_000) { pair.b.incoming.first() }
        assertEquals(0, heartbeat.size)

        session.close()
    }

    @Test
    fun `closing session reaches closed state`() = runTest {
        val pair = FakeLinkPair.create()
        val session = Session(
            connector = { pair.a },
            scope = backgroundScope,
            config = SessionConfig(keepalive = KeepalivePolicy.Disabled),
        )

        session.start()
        runCurrent()
        session.close()

        assertEquals(SessionState.Closed, session.state.value)
    }
}
