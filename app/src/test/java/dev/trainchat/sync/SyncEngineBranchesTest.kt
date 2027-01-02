package dev.trainchat.sync

import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Pong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncEngineBranchesTest {

    private class FakeTransport : dev.trainchat.chat.RoomTransport {
        private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 128)
        override val incoming = flow.asSharedFlow()
        val sent = mutableListOf<Message>()

        suspend fun deliver(message: Message) = flow.emit(message)
        override suspend fun send(message: Message) {
            sent += message
        }
    }

    private fun TestScope.engine(
        transport: FakeTransport,
        isHost: Boolean = false,
        now: () -> Long = { 1_000_000_000L },
        powerSaving: () -> Boolean = { false },
        audioOffsetMs: () -> Long = { 0L },
        playbackActiveProvider: (() -> Boolean)? = null,
    ): SyncEngine = SyncEngine(
        transport = transport,
        scope = backgroundScope,
        isHost = { isHost },
        clockNanos = now,
        powerSaving = powerSaving,
        audioOffsetMs = audioOffsetMs,
        playbackActiveProvider = playbackActiveProvider,
    )

    @Test
    fun `start is idempotent and restores playback active provider for guests`() = runTest {
        val transport = FakeTransport()
        val engine = engine(transport, playbackActiveProvider = { true })
        engine.start()
        engine.start()
        runCurrent()
        assertEquals(1, transport.sent.filterIsInstance<Ping>().size)

        engine.stop()
        engine.start()
        runCurrent()
        assertEquals(2, transport.sent.filterIsInstance<Ping>().size)
    }

    @Test
    fun `host does not start pinging`() = runTest {
        val transport = FakeTransport()
        val engine = engine(transport, isHost = true)
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `publish and sendCommand enforce role and position bounds`() = runTest {
        val guestTransport = FakeTransport()
        val guest = engine(guestTransport, isHost = false)
        guest.publish(5_000, true)
        guest.sendCommand(PlaybackAction.PAUSE, -1L)
        guest.sendCommand(PlaybackAction.SEEK, 604_800_000L + 1)
        assertTrue(guestTransport.sent.isEmpty())

        guest.sendCommand(PlaybackAction.PAUSE, 2_000L)
        assertEquals(1, guestTransport.sent.size)
        val command = guestTransport.sent.single() as PlaybackCommand
        assertEquals(2_000L, command.positionMs)

        val hostTransport = FakeTransport()
        val host = engine(hostTransport, isHost = true)
        host.sendCommand(PlaybackAction.PLAY, 1_000L)
        assertTrue(hostTransport.sent.isEmpty())
        host.publish(3_000L, true)
        assertEquals(1, hostTransport.sent.size)
    }

    @Test
    fun `holdLocalPause skips confirmed pause and clears on later paused anchor`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val engine = engine(transport, now = { now })
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 20_000_000L
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = now + 500_000_000L,
                sentAtNanos = now + 500_000_000L,
            ),
        )
        runCurrent()

        engine.noteLocalChange()
        engine.holdLocalPause()
        // Playing anchor is ignored while the local pause hold is active.
        now += 30_000_000L
        val stalePlaying = PlaybackAnchorMessage(positionMs = 1_000, hostTimeNanos = now + 500_000_000L, playing = true)
        transport.deliver(stalePlaying)
        runCurrent()
        assertNull(engine.remoteAnchor.value)
        assertFalse(engine.anchorIsFresh())

        // Confirmed paused anchor clears the hold and becomes fresh.
        now += 30_000_000L
        val paused = PlaybackAnchorMessage(positionMs = 1_000, hostTimeNanos = now + 500_000_000L, playing = false)
        transport.deliver(paused)
        runCurrent()
        assertEquals(paused, engine.remoteAnchor.value)
        assertTrue(engine.anchorIsFresh())

        // A later local action followed by a confirmed pause skips re-setting the hold.
        engine.noteLocalChange()
        engine.holdLocalPause()
        now += 30_000_000L
        val confirmedPause = PlaybackAnchorMessage(positionMs = 2_000, hostTimeNanos = now + 500_000_000L, playing = false)
        transport.deliver(confirmedPause)
        runCurrent()
        assertTrue(engine.anchorIsFresh())
        assertNotNull(engine.correctionFor(1_000L))
    }

    @Test
    fun `correctionFor returns null for host stale anchor and power saving dead zone`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val host = engine(transport, isHost = true)
        assertNull(host.correctionFor(0L))
        assertNull(host.errorMsFor(0L))

        val guest = engine(transport, now = { now }, powerSaving = { true })
        guest.start()
        guest.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 100_000_000L,
                sentAtNanos = ping.sentAtNanos + 100_000_000L,
            ),
        )
        runCurrent()
        now += 110_000_000L
        val anchor = PlaybackAnchorMessage(
            positionMs = 5_000,
            hostTimeNanos = 100_000_000L,
            playing = true,
        )
        transport.deliver(anchor)
        runCurrent()
        assertEquals(anchor, guest.remoteAnchor.value)
        val target = guest.errorMsFor(0L)!!
        // Small discrepancy stays inside the 90 ms power-save dead zone.
        assertNull(guest.correctionFor(target - 50L))
        assertEquals(50L, guest.errorMsFor(target - 50L))
        for (sign in listOf(-1L, 1L)) {
            assertNull(guest.correctionFor(target - sign * 89L))
            for (error in listOf(90L, 100L, 120L)) {
                val speed = requireNotNull(guest.correctionFor(target - sign * error)?.speed)
                assertEquals(sign * error.toDouble(), (speed - 1.0) * 4_000, 0.001)
            }
            assertEquals(target, guest.correctionFor(target - sign * 121L)?.seekToMs)
        }

        guest.noteLocalChange()
        assertFalse(guest.anchorIsFresh())
        assertNull(guest.correctionFor(target - 50L))
        assertNull(guest.errorMsFor(target - 50L))
    }

    @Test
    fun `remote seek consumes only its anchor not a newer host anchor already in transit`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val engine = engine(transport, now = { now })
        engine.start()
        runCurrent()
        transport.deliver(PlaybackAnchorMessage(1_000L, now, false))
        runCurrent()
        assertTrue(engine.anchorIsFresh())
        now += 1_000_000_000L
        engine.consumeRemoteAnchor()
        assertFalse(engine.anchorIsFresh())
        assertNull(engine.correctionFor(0L))

        // This was published after the first anchor but before the guest applied it.
        val next = PlaybackAnchorMessage(2_000L, now - 500_000_000L, false)
        now += 100_000_000L
        transport.deliver(next)
        runCurrent()
        assertEquals(next, engine.remoteAnchor.value)
        assertTrue(engine.anchorIsFresh())
        assertEquals(2_000L, engine.correctionFor(0L)?.seekToMs)
    }

    @Test
    fun `paused anchor computes target without clock offset and clamps audio offset`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val engine = engine(transport, now = { now }, audioOffsetMs = { 500L })
        engine.start()
        runCurrent()
        val paused = PlaybackAnchorMessage(positionMs = 10_000L, hostTimeNanos = now, playing = false)
        transport.deliver(paused)
        runCurrent()

        assertEquals(10_500L, engine.errorMsFor(0L))
        assertEquals(10_500L, engine.correctionFor(0L)?.seekToMs)
        for (invalid in listOf(-1L, Long.MIN_VALUE, Long.MAX_VALUE, MAX_POSITION_MS + 1)) {
            assertNull(engine.correctionFor(invalid))
            assertNull(engine.errorMsFor(invalid))
        }

        engine.invalidateRemoteAnchor()
        assertNull(engine.remoteAnchor.value)
        assertNull(engine.errorMsFor(0L))
    }

    @Test
    fun `host emits only in range playback commands`() = runTest {
        val transport = FakeTransport()
        val host = engine(transport, isHost = true)
        val commands = mutableListOf<PlaybackCommand>()
        backgroundScope.launch { host.commands.collect { commands += it } }
        host.start()
        runCurrent()

        transport.deliver(PlaybackCommand(PlaybackAction.PLAY, -1L))
        transport.deliver(PlaybackCommand(PlaybackAction.PLAY, 604_800_000L + 1))
        transport.deliver(PlaybackCommand(PlaybackAction.PLAY, 5_000L))
        runCurrent()

        assertEquals(1, commands.size)
        assertEquals(5_000L, commands.single().positionMs)
    }

    @Test
    fun `startPinging prunes stale pending pings when queue grows`() = runTest {
        val transport = FakeTransport()
        val engine = engine(
            transport,
            now = { testScheduler.currentTime * 1_000_000L },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        for (index in 0..35) {
            advanceTimeBy(SyncEngine.PING_INTERVAL_MS)
            runCurrent()
        }
        // Initial ping plus 36 interval pings; stale ones are pruned by TTL.
        assertEquals(37, transport.sent.filterIsInstance<Ping>().size)
        assertEquals(0, engine.sampleCount())

        val recent = transport.sent.filterIsInstance<Ping>().last()
        transport.deliver(Pong(nonce = recent.nonce, receivedAtNanos = 100L, sentAtNanos = 100L))
        runCurrent()
        assertEquals(1, engine.pongCount.value)
    }
}
