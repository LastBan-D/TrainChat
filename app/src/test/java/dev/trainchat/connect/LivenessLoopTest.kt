package dev.trainchat.connect

import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageCodec
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Pong
import dev.trainchat.proto.Role
import dev.trainchat.transport.FakeLinkPair
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LivenessLoopTest {
    @Test
    fun `liveness closes link when no pong arrives`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            handshakeTimeout = 300.seconds,
            workDispatcher = dispatcher,
        )
        session.start()
        val liveness = backgroundScope.launch(dispatcher) {
            runLivenessLoop(pair.a, session) { testScheduler.currentTime * 1_000_000L }
        }
        runCurrent()

        advanceTimeBy(20_000)
        runCurrent()

        assertFalse(liveness.isActive)
        assertFalse(runCatching { pair.a.send(byteArrayOf(1)) }.isSuccess)
        session.close()
        pair.simulateDisconnect()
    }

    @Test
    fun `pong before timeout is observed across the liveness coroutines`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            handshakeTimeout = 300.seconds,
            workDispatcher = dispatcher,
        )
        session.start()
        val liveness = backgroundScope.launch(dispatcher) {
            runLivenessLoop(pair.a, session) { testScheduler.currentTime * 1_000_000L }
        }
        runCurrent()

        advanceTimeBy(17_000)
        runCurrent()
        pair.b.send(MessageCodec.encode(Pong(nonce = 1, receivedAtNanos = 0, sentAtNanos = 0)))
        runCurrent()

        advanceTimeBy(18_000)
        runCurrent()
        assertTrue("a pong at 17 seconds keeps the loop alive at the exact 18 second boundary", liveness.isActive)
        assertTrue(runCatching { pair.a.send(byteArrayOf(1)) }.isSuccess)

        advanceTimeBy(1_000)
        pair.b.send(MessageCodec.encode(Pong(nonce = 2, receivedAtNanos = 0, sentAtNanos = 0)))
        runCurrent()
        advanceTimeBy(14_000)
        runCurrent()
        assertTrue("the newer pong extends the liveness window", liveness.isActive)

        liveness.cancelAndJoin()
        session.close()
        pair.simulateDisconnect()
    }
}
