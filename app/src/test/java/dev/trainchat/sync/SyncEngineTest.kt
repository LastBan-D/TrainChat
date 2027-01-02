package dev.trainchat.sync

import dev.trainchat.chat.RoomTransport
import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Pong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
class SyncEngineTest {

    private class FakeTransport : RoomTransport {
        private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
        override val incoming = flow.asSharedFlow()
        val sent = mutableListOf<Message>()

        suspend fun deliver(message: Message) = flow.emit(message)

        override suspend fun send(message: Message) {
            sent += message
        }
    }

    @Test
    fun `causal pause confirmation releases hold despite excessive clock offset`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
            signCommand = { it.copy(signature = "current-pause") },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 1_000_000_000L
        // RTT is asymmetric: estimate is 500 ms ahead of the actual host.
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 1_000_000_000L,
                sentAtNanos = ping.sentAtNanos + 1_000_000_000L,
            ),
        )
        runCurrent()
        assertEquals(500L, engine.offsetMs())
        assertEquals(502L, engine.offsetUncertaintyMs())
        engine.noteLocalChange()
        engine.holdLocalPause()
        assertTrue(engine.sendCommand(PlaybackAction.PAUSE, 1000L))
        now += 50_000_000L
        transport.deliver(PlaybackAnchorMessage(1000L, now, true, "previous-pause"))
        transport.deliver(PlaybackAnchorMessage(1000L, now, false, "previous-pause"))
        runCurrent()
        assertNull(engine.remoteAnchor.value)
        transport.deliver(PlaybackAnchorMessage(1000L, now, false, "current-pause"))
        runCurrent()
        assertTrue(engine.anchorIsFresh())
        now += 50_000_000L
        transport.deliver(PlaybackAnchorMessage(1000L, now, true, "current-pause"))
        runCurrent()
        assertTrue(engine.remoteAnchor.value?.playing == true)
    }

    @Test
    fun `host repeats applied pause proof and resets it on disconnect`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(transport, backgroundScope, isHost = { true })
        val pause = PlaybackCommand(PlaybackAction.PAUSE, 1000L, signature = "proof")
        engine.publish(1000L, false, pause)
        engine.publish(1000L, true)
        assertEquals(listOf("proof", "proof"), transport.sent.filterIsInstance<PlaybackAnchorMessage>().map { it.appliedPauseSignature })
        engine.stop()
        engine.publish(1000L, true)
        assertNull(transport.sent.filterIsInstance<PlaybackAnchorMessage>().last().appliedPauseSignature)
    }

    @Test
    fun `guest captures the anchor delivered immediately after start`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(transport = transport, scope = backgroundScope, isHost = { false })
        val anchor = PlaybackAnchorMessage(positionMs = 5_000, hostTimeNanos = 100, playing = true)

        engine.start()
        transport.deliver(anchor)
        runCurrent()

        assertEquals(anchor, engine.remoteAnchor.value)
    }

    @Test
    fun `guest estimates offset from pong`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )

        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 20_000_000 // 20 мс на путь туда
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 500_000_000 + 10_000_000,
                sentAtNanos = ping.sentAtNanos + 500_000_000 + 12_000_000,
            ),
        )
        runCurrent()

        assertEquals(501L, engine.offsetMs())
    }

    @Test
    fun `pong with unknown nonce does not update clock offset`() = runTest {
        var now = 1_500_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        // Liveness/heartbeat Pong has a different nonce and must be ignored.
        transport.deliver(
            Pong(
                nonce = Long.MIN_VALUE,
                receivedAtNanos = ping.sentAtNanos + 5_000_000,
                sentAtNanos = ping.sentAtNanos + 6_000_000,
            ),
        )
        runCurrent()
        assertNull(engine.offsetMs())

        // Correct nonce is accepted.
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 10_000_000,
                sentAtNanos = ping.sentAtNanos + 12_000_000,
            ),
        )
        runCurrent()
        assertEquals(11L, engine.offsetMs())
    }

    @Test
    fun `late pong beyond ttl does not update offset or counters`() = runTest {
        var now = 1_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()

        now += SyncEngine.PENDING_PING_TTL_NANOS + 1
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos - 30_000_000_000L,
                sentAtNanos = ping.sentAtNanos - 30_000_000_000L,
            ),
        )
        runCurrent()

        assertNull(engine.offsetMs())
        assertEquals(0, engine.sampleCount())
        assertEquals(0, engine.pongCount.value)
    }

    @Test
    fun `pong at ttl boundary and negative offset are accepted`() = runTest {
        var now = 2_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()

        now += SyncEngine.PENDING_PING_TTL_NANOS
        val hostTime = ping.sentAtNanos + SyncEngine.PENDING_PING_TTL_NANOS / 2
        transport.deliver(Pong(nonce = ping.nonce, receivedAtNanos = hostTime, sentAtNanos = hostTime))
        runCurrent()

        assertEquals(0L, engine.offsetMs())
        assertEquals(1, engine.sampleCount())
        assertEquals(1, engine.pongCount.value)

        engine.stop()
        now = 3_000_000_000L
        val negativeTransport = FakeTransport()
        val negativeEngine = SyncEngine(
            transport = negativeTransport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        negativeEngine.start()
        negativeEngine.setPlaybackActive(true)
        runCurrent()
        val negativePing = negativeTransport.sent.filterIsInstance<Ping>().first()
        now += 10_000_000L
        val behindBy = 200_000_000L
        negativeTransport.deliver(
            Pong(
                nonce = negativePing.nonce,
                receivedAtNanos = negativePing.sentAtNanos - behindBy,
                sentAtNanos = negativePing.sentAtNanos - behindBy,
            ),
        )
        runCurrent()

        assertEquals(-205L, negativeEngine.offsetMs())
        assertEquals(1, negativeEngine.pongCount.value)
    }

    @Test
    fun `pong timestamp arithmetic overflow is rejected`() = runTest {
        var now = 4_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 1_000_000L
        transport.deliver(
            Pong(nonce = ping.nonce, receivedAtNanos = Long.MAX_VALUE, sentAtNanos = Long.MIN_VALUE),
        )
        runCurrent()

        assertNull(engine.offsetMs())
        assertEquals(0, engine.sampleCount())
        assertEquals(0, engine.pongCount.value)
    }

    @Test
    fun `guest seeks when far behind`() = runTest {
        var now = 2_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 10_000_000
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 5_000_000,
                sentAtNanos = ping.sentAtNanos + 6_000_000,
            ),
        )
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(
                positionMs = 60_000,
                hostTimeNanos = now,
                playing = true,
            ),
        )
        runCurrent()

        val correction = engine.correctionFor(currentPositionMs = 55_000)

        assertNotNull(correction)
        assertEquals(60_000L, correction!!.seekToMs)
    }

    @Test
    fun `guest does nothing when in sync`() = runTest {
        var now = 3_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos,
                sentAtNanos = ping.sentAtNanos,
            ),
        )
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(
                positionMs = 10_000,
                hostTimeNanos = now,
                playing = true,
            ),
        )
        runCurrent()

        assertNull(engine.correctionFor(currentPositionMs = 10_000))
    }

    @Test
    fun `guest closes a quarter-second start offset in one tick`() = runTest {
        // Трасса 14.12: после старта гость отстаёт на 150–430 мс, а подстройка
        // скоростью (≤50 мс/с) держала расхождение выше 100 мс больше пяти секунд.
        var now = 8_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 10_000_000
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 5_000_000,
                sentAtNanos = ping.sentAtNanos + 6_000_000,
            ),
        )
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 5_000, hostTimeNanos = now, playing = true),
        )
        runCurrent()

        val correction = engine.correctionFor(currentPositionMs = 4_750)

        assertNotNull(correction)
        assertEquals("догон должен быть сразу, а не за пять секунд", 5_000L, correction!!.seekToMs)
    }

    @Test
    fun `guest smooths a small offset with speed`() = runTest {
        var now = 8_500_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 10_000_000
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 5_000_000,
                sentAtNanos = ping.sentAtNanos + 6_000_000,
            ),
        )
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 5_000, hostTimeNanos = now, playing = true),
        )
        runCurrent()

        val correction = engine.correctionFor(currentPositionMs = 4_920)

        assertNotNull(correction)
        assertNull("мелкое расхождение нельзя закрывать перемоткой", correction!!.seekToMs)
        assertTrue("ошибка 80 мс должна выравниваться скоростью", correction.speed != null)
    }

    @Test
    fun `guest follows host seek while paused`() = runTest {
        var now = 3_500_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos,
                sentAtNanos = ping.sentAtNanos,
            ),
        )
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 60_000, hostTimeNanos = now, playing = false),
        )
        runCurrent()

        val correction = engine.correctionFor(currentPositionMs = 5_000)
        assertNotNull(correction)
        assertEquals(60_000L, correction!!.seekToMs)
        assertNull(engine.correctionFor(currentPositionMs = 60_000))
    }

    @Test
    fun `stale anchor is ignored after local seek until new anchor arrives`() = runTest {
        var now = 4_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos,
                sentAtNanos = ping.sentAtNanos,
            ),
        )
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 60_000, hostTimeNanos = now, playing = true),
        )
        runCurrent()

        // Пользователь перемотал: старый якорь не должен тянуть плеер назад.
        engine.noteLocalChange()
        assertNull(engine.correctionFor(currentPositionMs = 0))

        // Новый якорь от хоста снова становится авторитетным.
        now += 1_000_000_000
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 60_000, hostTimeNanos = now, playing = true),
        )
        runCurrent()

        val correction = engine.correctionFor(currentPositionMs = 0)
        assertNotNull(correction)
        assertEquals(60_000L, correction!!.seekToMs)
    }

    @Test
    fun `in-flight anchor older than local action by host clock is ignored`() = runTest {
        var now = 4_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        transport.deliver(
            Pong(nonce = ping.nonce, receivedAtNanos = ping.sentAtNanos, sentAtNanos = ping.sentAtNanos),
        )
        runCurrent()

        engine.noteLocalChange()
        // Anchor published by the host before our command reached it, arriving after noteLocalChange.
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 60_000, hostTimeNanos = now - 500_000_000, playing = false),
        )
        runCurrent()
        assertNull("stale in-flight anchor must not become authoritative", engine.remoteAnchor.value)
        assertNull(engine.correctionFor(currentPositionMs = 5_000))

        // The host's answer after processing the command is accepted.
        now += 1_000_000_000
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 65_000, hostTimeNanos = now, playing = false),
        )
        runCurrent()
        assertEquals(65_000L, engine.correctionFor(currentPositionMs = 5_000)?.seekToMs)
    }

    @Test
    fun `audio safety pause survives reconnect and failed command until explicit play`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(transport, backgroundScope, { false })
        engine.start()
        engine.holdAudioPause()
        engine.clearLocalPauseHold()
        engine.stop()
        engine.start()
        transport.deliver(PlaybackAnchorMessage(positionMs = 100, hostTimeNanos = 100, playing = true))
        runCurrent()
        assertNull(engine.remoteAnchor.value)
        engine.resumeAudio()
        transport.deliver(PlaybackAnchorMessage(positionMs = 100, hostTimeNanos = 101, playing = true))
        runCurrent()
        assertNotNull(engine.remoteAnchor.value)
    }

    @Test
    fun `commands stay ordered across delayed signing and expire on room change`() = runTest {
        val transport = FakeTransport()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var room = "a"
        val engine = SyncEngine(
            transport,
            backgroundScope,
            { false },
            commandContext = { room },
            signCommand = {
                if (it.action == PlaybackAction.PLAY) gate.await()
                it
            },
        )
        launch { engine.sendCommand(PlaybackAction.PLAY, 10) }
        launch { engine.sendCommand(PlaybackAction.PAUSE, 11) }
        runCurrent()
        assertTrue(transport.sent.isEmpty())
        gate.complete(Unit)
        runCurrent()
        val actions = transport.sent.filterIsInstance<PlaybackCommand>().map { it.action }
        assertEquals(listOf(PlaybackAction.PLAY, PlaybackAction.PAUSE), actions)
        val stale = SyncEngine(
            transport,
            backgroundScope,
            { false },
            commandContext = { room },
            signCommand = {
                room = "b"
                it
            },
        )
        assertFalse(stale.sendCommand(PlaybackAction.PLAY, 12))
        assertEquals(2, transport.sent.size)
    }

    @Test
    fun `local pause hold ignores playing anchors until host confirms pause or user plays`() = runTest {
        var now = 4_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        runCurrent()

        engine.holdLocalPause()
        transport.deliver(PlaybackAnchorMessage(positionMs = 10_000, hostTimeNanos = now, playing = true))
        runCurrent()
        assertNull("playing anchor must not override local noisy/focus pause", engine.remoteAnchor.value)

        now += 1_000_000_000
        transport.deliver(PlaybackAnchorMessage(positionMs = 10_000, hostTimeNanos = now, playing = false))
        runCurrent()
        assertNotNull("host pause confirmation clears the hold", engine.remoteAnchor.value)
        assertEquals(10_000L, engine.correctionFor(currentPositionMs = 0)?.seekToMs)
    }

    @Test
    fun `host publishes anchors`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { true },
            clockNanos = { 5_000L },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        engine.publish(positionMs = 42_000, playing = true)

        val anchor = transport.sent.filterIsInstance<PlaybackAnchorMessage>().single()
        assertEquals(42_000, anchor.positionMs)
        assertTrue(anchor.playing)
    }

    @Test
    fun `host ignores remote anchors`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { true },
            clockNanos = { 0L },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 1_000, hostTimeNanos = 0, playing = true),
        )
        runCurrent()

        assertNull(engine.correctionFor(0))
    }

    @Test
    fun `pings are sent only during playback`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { 0L },
        )
        engine.start()
        runCurrent()

        assertTrue("в простое пингов быть не должно", transport.sent.none { it is Ping })

        engine.setPlaybackActive(true)
        runCurrent()

        assertTrue("во время фильма пинги нужны", transport.sent.any { it is Ping })
    }

    @Test
    fun `power saving reduces pings during playback`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { 0L },
            powerSaving = { true },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val afterFirst = transport.sent.count { it is Ping }
        assertEquals(1, afterFirst)
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals("за 5 секунд должен быть только один пинг", afterFirst, transport.sent.count { it is Ping })
    }

    @Test
    fun `pings resume after reconnect while playback continues`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { 0L },
            playbackActiveProvider = { true },
        )
        engine.start()
        runCurrent()
        assertTrue("до реконнекта пинг должен уйти", transport.sent.any { it is Ping })

        // Разрыв связи: appGraph вызывает stop(), затем start().
        engine.stop()
        val before = transport.sent.count { it is Ping }
        engine.start()
        runCurrent()

        assertTrue(
            "после реконнекта пинги должны возобновиться без событий плеера",
            transport.sent.count { it is Ping } > before,
        )
    }

    @Test
    fun `guest aligns to paused host without clock offset`() = runTest {
        var now = 6_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        runCurrent()

        // Ни одного Pong не было: смещение часов ещё неизвестно.
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 42_000, hostTimeNanos = now, playing = false),
        )
        runCurrent()

        val correction = engine.correctionFor(currentPositionMs = 1_000)
        assertNotNull("поздний гость должен догнать паузу хоста", correction)
        assertEquals(42_000L, correction!!.seekToMs)
    }

    @Test
    fun `guest aligns to playing host as soon as first pong arrives`() = runTest {
        var now = 7_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()

        val ping = transport.sent.filterIsInstance<Ping>().first()
        // Якорь идущего хоста пришёл раньше первого Pong: цель пока неизвестна.
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 42_000, hostTimeNanos = now, playing = true),
        )
        runCurrent()

        assertNull("без смещения часов позицию хоста не посчитать", engine.correctionFor(0))
        assertEquals(0, engine.pongCount.value)

        now += 10_000_000
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 5_000_000,
                sentAtNanos = ping.sentAtNanos + 6_000_000,
            ),
        )
        runCurrent()

        // Как только смещение появилось, тот же якорь уже даёт позицию —
        // это и есть немедленный догон при позднем подключении.
        assertEquals(1, engine.pongCount.value)
        val correction = engine.correctionFor(currentPositionMs = 0)
        assertNotNull(correction)
        // 42000 + (10 мс хода + 0.5 мс смещения часов) — точная цель, чтобы
        // тест ловил и ошибку знака смещения, и потерю пересчёта.
        assertEquals(42_010L, correction!!.seekToMs)
    }

    @Test
    fun `host receives playback command from guest`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { true },
            clockNanos = { 0L },
        )
        engine.start()
        runCurrent()

        val received = async { engine.commands.first() }
        transport.deliver(PlaybackCommand(PlaybackAction.PAUSE, 1_500))
        runCurrent()

        val command = received.await()
        assertEquals(PlaybackAction.PAUSE, command.action)
        assertEquals(1_500, command.positionMs)
    }

    @Test
    fun `guest ignores anchor with out of range position`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(transport = transport, scope = backgroundScope, isHost = { false })
        engine.start()

        transport.deliver(PlaybackAnchorMessage(positionMs = -1, hostTimeNanos = 1, playing = false))
        transport.deliver(PlaybackAnchorMessage(positionMs = MAX_POSITION_MS + 1, hostTimeNanos = 1, playing = true))
        runCurrent()

        assertNull(engine.remoteAnchor.value)
    }

    @Test
    fun `host ignores out of range playback command and clamps target`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { true },
            clockNanos = { 0L },
        )
        val received = mutableListOf<PlaybackCommand>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.commands.collect { received += it }
        }
        engine.start()
        runCurrent()

        transport.deliver(PlaybackCommand(PlaybackAction.SEEK, -10))
        transport.deliver(PlaybackCommand(PlaybackAction.SEEK, MAX_POSITION_MS + 1))
        transport.deliver(PlaybackCommand(PlaybackAction.PAUSE, 1_500))
        runCurrent()

        assertEquals(listOf(1_500L), received.map { it.positionMs })
        collector.cancel()

        val guestTransport = FakeTransport()
        val guest = SyncEngine(
            transport = guestTransport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { 0L },
        )
        guest.start()
        guestTransport.deliver(
            PlaybackAnchorMessage(
                positionMs = Long.MAX_VALUE,
                hostTimeNanos = Long.MIN_VALUE,
                playing = true,
            ),
        )
        runCurrent()
        assertNull(guest.remoteAnchor.value)
    }

    @Test
    fun `guest sends playback command`() = runTest {
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { 0L },
        )

        engine.sendCommand(PlaybackAction.SEEK, 5_000)

        val sent = transport.sent.filterIsInstance<PlaybackCommand>().single()
        assertEquals(PlaybackAction.SEEK, sent.action)
        assertEquals(5_000, sent.positionMs)
    }

    @Test
    fun `in-flight anchor with unknown offset after local action is ignored`() = runTest {
        var now = 5_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        runCurrent()

        engine.holdLocalPause()
        engine.noteLocalChange()
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 10_000, hostTimeNanos = now, playing = false),
        )
        runCurrent()

        assertNull(
            "without a clock offset a paused anchor cannot clear the local hold",
            engine.remoteAnchor.value,
        )
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 10_000, hostTimeNanos = now, playing = true),
        )
        runCurrent()
        assertNull(engine.remoteAnchor.value)
    }

    @Test
    fun `freshness filter compares host clock with non-zero offset`() = runTest {
        var now = 4_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        now += 10_000_000L
        transport.deliver(
            Pong(
                nonce = ping.nonce,
                receivedAtNanos = ping.sentAtNanos + 500_000_000L,
                sentAtNanos = ping.sentAtNanos + 502_000_000L,
            ),
        )
        runCurrent()
        val offsetNanos = 496_000_000L
        assertEquals(496L, engine.offsetMs())

        val localChange = now
        engine.noteLocalChange()
        transport.deliver(
            PlaybackAnchorMessage(
                positionMs = 10_000,
                hostTimeNanos = localChange + offsetNanos - 1,
                playing = false,
            ),
        )
        runCurrent()
        assertNull("anchor older than local action by host clock is stale", engine.remoteAnchor.value)

        transport.deliver(
            PlaybackAnchorMessage(
                positionMs = 10_000,
                hostTimeNanos = localChange + offsetNanos,
                playing = false,
            ),
        )
        runCurrent()
        assertNotNull("anchor at/after local action is fresh", engine.remoteAnchor.value)
    }

    @Test
    fun `anchor freshness helper fails closed on unknown or overflowing offset`() {
        assertTrue(isAnchorFreshAfterLocalAction(1L, Long.MIN_VALUE, null))
        assertFalse(isAnchorFreshAfterLocalAction(1_500L, 1_000L, null))
        assertFalse(
            "overflowing local-change host time must reject the anchor",
            isAnchorFreshAfterLocalAction(100L, Long.MAX_VALUE - 5L, 100L),
        )
        assertFalse(isAnchorFreshAfterLocalAction(1_499L, 1_000L, 500L))
        assertTrue(isAnchorFreshAfterLocalAction(1_500L, 1_000L, 500L))
    }

    @Test
    fun `local pause hold survives anchor invalidation within the same connection`() = runTest {
        var now = 3_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        runCurrent()
        engine.holdLocalPause()
        engine.invalidateRemoteAnchor()

        transport.deliver(PlaybackAnchorMessage(positionMs = 10_000, hostTimeNanos = now, playing = true))
        runCurrent()
        assertNull("playing anchor must not release hold after invalidate", engine.remoteAnchor.value)

        transport.deliver(PlaybackAnchorMessage(positionMs = 10_000, hostTimeNanos = now, playing = false))
        runCurrent()
        assertNotNull("host pause confirmation clears the hold", engine.remoteAnchor.value)
        assertEquals(10_000L, engine.correctionFor(currentPositionMs = 0)?.seekToMs)

        now += 1_000_000_000L
        transport.deliver(PlaybackAnchorMessage(positionMs = 12_000, hostTimeNanos = now, playing = true))
        runCurrent()
        assertEquals(12_000L, engine.remoteAnchor.value?.positionMs)
        assertTrue(engine.remoteAnchor.value?.playing == true)
    }

    @Test
    fun `paused reconnect calibrates without play and rejects old pause anchors`() = runTest {
        var now = 6_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        engine.setPlaybackActive(true)
        runCurrent()
        val ping = transport.sent.filterIsInstance<Ping>().first()
        transport.deliver(
            Pong(nonce = ping.nonce, receivedAtNanos = ping.sentAtNanos, sentAtNanos = ping.sentAtNanos),
        )
        runCurrent()
        assertEquals(0L, engine.offsetMs())

        engine.holdLocalPause()
        now += 10_000_000L
        engine.noteLocalChange()
        val localChange = now
        val pingsBeforeReconnect = transport.sent.filterIsInstance<Ping>().size
        engine.stop()
        engine.start()
        runCurrent()

        // Offset is reset by stop(); a stale paused anchor is unverifiable and rejected.
        transport.deliver(
            PlaybackAnchorMessage(positionMs = 5_000, hostTimeNanos = localChange - 1, playing = false),
        )
        runCurrent()
        assertNull(engine.remoteAnchor.value)

        assertEquals(pingsBeforeReconnect + 1, transport.sent.filterIsInstance<Ping>().size)
        val ping2 = transport.sent.filterIsInstance<Ping>().last()
        transport.deliver(
            Pong(nonce = ping.nonce, receivedAtNanos = ping.sentAtNanos, sentAtNanos = ping.sentAtNanos),
        )
        runCurrent()
        assertNull("a reply to an old connection must not calibrate the new connection", engine.offsetMs())
        transport.deliver(
            Pong(nonce = ping2.nonce, receivedAtNanos = ping2.sentAtNanos, sentAtNanos = ping2.sentAtNanos),
        )
        runCurrent()
        assertEquals(0L, engine.offsetMs())

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 5_000, hostTimeNanos = localChange - 1, playing = false),
        )
        runCurrent()
        assertNull("an old anchor must be ignored after reconnect", engine.remoteAnchor.value)

        transport.deliver(
            PlaybackAnchorMessage(positionMs = 6_000, hostTimeNanos = localChange + 1, playing = true),
        )
        runCurrent()
        assertTrue("host playback must resume sync even if the old pause was never applied", engine.remoteAnchor.value?.playing == true)

        advanceTimeBy(SyncEngine.PING_INTERVAL_MS * 2)
        runCurrent()
        assertEquals(pingsBeforeReconnect + 1, transport.sent.filterIsInstance<Ping>().size)
    }

    @Test
    fun `explicit play clears local pause hold`() = runTest {
        var now = 7_000_000_000L
        val transport = FakeTransport()
        val engine = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { false },
            clockNanos = { now },
        )
        engine.start()
        runCurrent()
        engine.holdLocalPause()
        transport.deliver(PlaybackAnchorMessage(positionMs = 1_000, hostTimeNanos = now, playing = true))
        runCurrent()
        assertNull(engine.remoteAnchor.value)

        engine.clearLocalPauseHold()
        now += 1_000_000L
        transport.deliver(PlaybackAnchorMessage(positionMs = 2_000, hostTimeNanos = now, playing = true))
        runCurrent()
        assertEquals(2_000L, engine.remoteAnchor.value?.positionMs)
    }
}
