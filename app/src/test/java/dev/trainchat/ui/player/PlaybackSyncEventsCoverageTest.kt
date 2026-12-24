package dev.trainchat.ui.player

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.RoomTransport
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.connect.SessionHistory
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MediaReadinessTracker
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Role
import dev.trainchat.sync.SyncEngine
import java.lang.reflect.Proxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Behavioral branch coverage for app-lifetime [bindPlaybackSyncEvents] player events. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@Suppress("DEPRECATION")
class PlaybackSyncEventsCoverageTest {

    private val uri = Uri.parse("content://movie/sync")
    private val localMedia = MediaInfo(name = "Movie", sizeBytes = 100L, durationMs = 10_000L, sha256 = "a".repeat(64))

    @Before
    fun setUp() {
        MovieSelectionStore.clear()
        DiagnosticsLog.clear()
        RemoteControlGuard.clear()
        PlaybackSeam.clear()
    }

    @After
    fun tearDown() {
        PlaybackSeam.clear()
        MovieSelectionStore.clear()
        DiagnosticsLog.clear()
        RemoteControlGuard.clear()
    }

    private class RecordingTransport : RoomTransport {
        private val messages = MutableSharedFlow<Message>(extraBufferCapacity = 32)
        override val incoming: Flow<Message> = messages
        val sent = mutableListOf<Message>()

        override suspend fun send(message: Message) {
            sent += message
        }

        fun emit(message: Message) {
            check(messages.tryEmit(message))
        }
    }

    private class FakePlayer {
        val listeners = mutableListOf<Player.Listener>()
        var released = false
        var playWhenReady = false
        var playbackState = Player.STATE_READY
        var currentPosition = 0L
        var currentMediaItem: MediaItem? = MediaItem.fromUri("content://movie/sync")
        val seekCalls = mutableListOf<Long>()
        var playCalls = 0

        val proxy: ExoPlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java),
        ) { instance, method, args ->
            when (method.name) {
                "addListener" -> {
                    listeners += args[0] as Player.Listener
                    null
                }

                "removeListener" -> {
                    listeners -= args[0] as Player.Listener
                    null
                }

                "isReleased" -> released
                "getPlayWhenReady" -> playWhenReady
                "getPlaybackState" -> playbackState
                "getCurrentPosition" -> currentPosition
                "getCurrentMediaItem" -> currentMediaItem
                "play" -> {
                    playCalls += 1
                    null
                }

                "seekTo" -> {
                    seekCalls += (args[0] as Number).toLong()
                    null
                }

                "toString" -> "FakeExoPlayer"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === args?.firstOrNull()
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    Double::class.javaPrimitiveType -> 0.0
                    else -> null
                }
            }
        } as ExoPlayer

        fun listener(): Player.Listener = listeners.single()
    }

    private class Fixture(
        val transport: RecordingTransport,
        val connection: ConnectionManager,
        val sync: SyncEngine,
        val player: FakePlayer,
    )

    private fun TestScope.fixture(
        host: Boolean,
        connected: Boolean = true,
        clock: () -> Long = { 100L },
        localMediaInfo: MediaInfo? = localMedia,
    ): Fixture {
        val transport = RecordingTransport()
        val connection = ConnectionManager(
            context = ApplicationProvider.getApplicationContext(),
            scope = backgroundScope,
            deviceName = "Test",
            transport = SwitchableTransport(backgroundScope),
            localDeviceId = "local",
            identity = SoftwareDeviceIdentity,
            localMedia = { null },
            requireApproval = false,
            openLink = { _, _, _ -> kotlinx.coroutines.awaitCancellation() },
            localAddressEntries = { emptyList() },
            sessionHistory = SessionHistory.None,
        )
        setRole(connection, host)
        if (connected) connection.setStatusForTest(ConnectionStatus.Connected)
        if (localMediaInfo != null) connection.setPeerForTest(DeviceInfo(role = Role.HOST, name = "Аня", media = localMediaInfo))
        val sync = SyncEngine(
            transport = transport,
            scope = backgroundScope,
            isHost = { connection.isHost },
            clockNanos = clock,
            localId = { "local" },
        )
        return Fixture(transport, connection, sync, FakePlayer())
    }

    private fun TestScope.startBind(f: Fixture): Job = launch(start = CoroutineStart.UNDISPATCHED) {
        bindPlaybackSyncEvents(f.player.proxy, backgroundScope, f.connection, f.sync)
    }

    private fun FakePlayer.activePrepared(prepared: Boolean): ExoPlayer {
        val (path, generation) = selection()
        PlaybackSeam.activate(proxy, if (prepared) path else null, generation)
        return proxy
    }

    private fun selection(): Pair<String, Long> {
        MovieSelectionStore.select(uri, "Movie", localMedia, "rev-1")
        return uri.toString() to MovieSelectionStore.contentGeneration.value
    }

    private fun positionInfo(positionMs: Long): Player.PositionInfo =
        Player.PositionInfo(null, 0, null, 0, positionMs, positionMs, -1, -1)

    @Test
    fun `host play events publish anchors with current intent and position`() = runTest {
        val f = fixture(host = true)
        f.player.currentPosition = 4_200L
        f.player.playWhenReady = false
        f.player.activePrepared(prepared = true)
        val job = startBind(f)
        runCurrent()
        assertEquals(1, f.player.listeners.size)

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = false,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
        )
        runCurrent()
        assertEquals(
            listOf<Message>(PlaybackAnchorMessage(positionMs = 4_200L, hostTimeNanos = 100L, playing = false)),
            f.transport.sent,
        )

        f.player.playWhenReady = true
        f.player.listener().onIsPlayingChanged(true)
        runCurrent()
        assertEquals(2, f.transport.sent.size)
        assertEquals(
            PlaybackAnchorMessage(positionMs = 4_200L, hostTimeNanos = 100L, playing = true),
            f.transport.sent.last(),
        )

        f.player.listener().onIsPlayingChanged(false)
        runCurrent()
        assertEquals("playing=false on host must not publish another anchor", 2, f.transport.sent.size)

        job.cancelAndJoin()
        assertTrue("bind cancellation must remove the player listener", f.player.listeners.isEmpty())
    }

    @Test
    fun `host events are gated by prepared state and connected status`() = runTest {
        val f = fixture(host = true)
        f.player.playWhenReady = true
        f.player.currentPosition = 1_500L
        f.player.activePrepared(prepared = false)
        val job = startBind(f)

        f.player.listener().onIsPlayingChanged(true)
        runCurrent()
        assertTrue("unprepared player must not publish", f.transport.sent.isEmpty())

        val (path, generation) = selection()
        PlaybackSeam.activate(f.player.proxy, path, generation)
        f.connection.setStatusForTest(ConnectionStatus.Hosting)
        f.player.listener().onIsPlayingChanged(true)
        runCurrent()
        assertTrue("disconnected host must not publish", f.transport.sent.isEmpty())

        f.connection.setStatusForTest(ConnectionStatus.Connected)
        f.player.listener().onIsPlayingChanged(true)
        runCurrent()
        assertEquals(
            listOf<Message>(PlaybackAnchorMessage(positionMs = 1_500L, hostTimeNanos = 100L, playing = true)),
            f.transport.sent,
        )
        job.cancelAndJoin()
    }

    @Test
    fun `released player and non-active player events are ignored`() = runTest {
        val f = fixture(host = true)
        f.player.playWhenReady = true
        f.player.activePrepared(prepared = true)
        val job = startBind(f)

        f.player.released = true
        f.player.listener().onIsPlayingChanged(true)
        f.player.listener().onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        f.player.listener().onPlaybackStateChanged(Player.STATE_ENDED)
        f.player.listener().onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(5_000L),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        runCurrent()
        assertTrue("released active player must be ignored", f.transport.sent.isEmpty())
        assertTrue("released player must not seek or restart", f.player.seekCalls.isEmpty() && f.player.playCalls == 0)

        f.player.released = false
        PlaybackSeam.activate(null, null, 0L)
        f.player.listener().onIsPlayingChanged(true)
        f.player.listener().onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(6_000L),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        runCurrent()
        assertTrue("player that is not active must be ignored", f.transport.sent.isEmpty())
        assertTrue(DiagnosticsLog.entries.value.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun `guest playing change drives sync activity and never publishes anchor`() = runTest {
        val f = fixture(host = false)
        f.sync.start()
        f.player.playWhenReady = false
        f.player.activePrepared(prepared = false)
        val job = startBind(f)
        runCurrent()
        assertTrue("playback is inactive until player reports playing", f.transport.sent.isEmpty())

        f.player.playWhenReady = true
        f.player.currentMediaItem = MediaItem.fromUri(uri)
        f.player.playbackState = Player.STATE_READY
        f.player.listener().onIsPlayingChanged(true)
        runCurrent()
        assertEquals(listOf<Message>(Ping(nonce = 0L, sentAtNanos = 100L)), f.transport.sent)

        f.player.playWhenReady = false
        f.player.listener().onIsPlayingChanged(false)
        runCurrent()
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals("inactive playback must stop pings", 1, f.transport.sent.size)
        job.cancelAndJoin()
    }

    @Test
    fun `active popup binding activates sync immediately while inactive player does not`() = runTest {
        val active = fixture(host = false)
        active.sync.start()
        active.player.playWhenReady = true
        active.player.currentMediaItem = MediaItem.fromUri(uri)
        active.player.playbackState = Player.STATE_READY
        active.player.activePrepared(prepared = false)
        val job = startBind(active)
        runCurrent()
        assertEquals(listOf<Message>(Ping(nonce = 0L, sentAtNanos = 100L)), active.transport.sent)
        job.cancelAndJoin()

        val inactive = fixture(host = false)
        PlaybackSeam.clear()
        inactive.sync.start()
        inactive.player.playWhenReady = true
        inactive.player.currentMediaItem = MediaItem.fromUri(uri)
        inactive.player.playbackState = Player.STATE_READY
        val inactiveJob = startBind(inactive)
        runCurrent()
        assertTrue("inactive player binding must not activate sync", inactive.transport.sent.isEmpty())
        inactiveJob.cancelAndJoin()
    }

    @Test
    fun `guest local play clears background pause and sends PLAY command`() = runTest {
        val f = fixture(host = false)
        f.player.currentPosition = 1_200L
        f.player.playWhenReady = true
        f.player.activePrepared(prepared = true)
        f.sync.backgroundPaused = true
        f.sync.holdLocalPause()
        val job = startBind(f)

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = true,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        )
        runCurrent()

        assertFalse("explicit local play must lift background pause", f.sync.backgroundPaused)
        assertEquals(
            listOf<Message>(PlaybackCommand(action = PlaybackAction.PLAY, positionMs = 1_200L, senderId = "local")),
            f.transport.sent,
        )
        job.cancelAndJoin()
    }

    @Test
    fun `guest local play clears pause hold even when media is not allowed`() = runTest {
        val f = fixture(host = false, localMediaInfo = null)
        f.sync.start()
        runCurrent()
        f.transport.emit(PlaybackAnchorMessage(positionMs = 1_000L, hostTimeNanos = 0L, playing = false))
        runCurrent()
        assertTrue("paused anchor without local action is fresh", f.sync.anchorIsFresh())

        f.sync.holdLocalPause()
        assertFalse("armed local pause hold must block freshness", f.sync.anchorIsFresh())
        f.sync.backgroundPaused = true
        f.player.activePrepared(prepared = false)
        val job = startBind(f)

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = true,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        )
        runCurrent()

        assertFalse(f.sync.backgroundPaused)
        assertTrue("explicit play must clear local pause hold", f.sync.anchorIsFresh())
        assertTrue("disallowed media context must not send command", f.transport.sent.isEmpty())
        job.cancelAndJoin()
    }

    @Test
    fun `guest user pause sends PAUSE only while background pause is off`() = runTest {
        val f = fixture(host = false)
        f.player.currentPosition = 2_500L
        f.player.playWhenReady = false
        f.player.activePrepared(prepared = true)
        val job = startBind(f)

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = false,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        )
        runCurrent()
        assertEquals(
            listOf<Message>(PlaybackCommand(action = PlaybackAction.PAUSE, positionMs = 2_500L, senderId = "local")),
            f.transport.sent,
        )

        f.sync.backgroundPaused = true
        f.player.currentPosition = 3_000L
        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = false,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        )
        runCurrent()
        assertEquals("background-paused guest must not send another PAUSE", 1, f.transport.sent.size)
        assertTrue(f.sync.backgroundPaused)
        job.cancelAndJoin()
    }

    @Test
    fun `guest audio interruption pause bypasses suppression and background pause`() = runTest {
        val f = fixture(host = false)
        RemoteControlGuard.nanoTimeProvider = { 0L }
        f.sync.backgroundPaused = true
        f.player.currentPosition = 3_000L
        f.player.activePrepared(prepared = true)
        RemoteControlGuard.markRemoteChange(3_000L, RemoteControlGuard.Kind.PLAY_STATE)
        val job = startBind(f)

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = false,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY,
        )
        runCurrent()
        f.player.currentPosition = 3_100L
        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = false,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
        )
        runCurrent()

        assertEquals(
            listOf<Message>(
                PlaybackCommand(action = PlaybackAction.PAUSE, positionMs = 3_000L, senderId = "local"),
                PlaybackCommand(action = PlaybackAction.PAUSE, positionMs = 3_100L, senderId = "local"),
            ),
            f.transport.sent,
        )
        assertTrue("audio interruption must not clear background pause", f.sync.backgroundPaused)
        job.cancelAndJoin()
    }

    @Test
    fun `guest remote and suppressed local commands follow one-shot guard`() = runTest {
        val f = fixture(host = false)
        RemoteControlGuard.nanoTimeProvider = { 0L }
        f.player.currentPosition = 1_500L
        f.player.playWhenReady = true
        f.player.activePrepared(prepared = true)
        RemoteControlGuard.markRemoteChange(1_500L, RemoteControlGuard.Kind.PLAY_STATE)
        val job = startBind(f)

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = true,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
        )
        runCurrent()
        assertTrue("remote echo must be suppressed once", f.transport.sent.isEmpty())

        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = true,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE,
        )
        runCurrent()
        assertEquals(
            listOf<Message>(PlaybackCommand(action = PlaybackAction.PLAY, positionMs = 1_500L, senderId = "local")),
            f.transport.sent,
        )

        f.player.playWhenReady = false
        f.player.listener().onPlayWhenReadyChanged(
            playWhenReady = false,
            reason = Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM,
        )
        runCurrent()
        assertEquals("non-local reason must not send command", 1, f.transport.sent.size)
        job.cancelAndJoin()
    }

    @Test
    fun `guest seek sends command only when not suppressed and media allowed`() = runTest {
        val f = fixture(host = false)
        RemoteControlGuard.nanoTimeProvider = { 0L }
        f.player.activePrepared(prepared = true)
        val job = startBind(f)

        f.player.listener().onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(9_000L),
            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
        )
        runCurrent()
        assertTrue("non-seek discontinuity must be ignored", f.transport.sent.isEmpty())

        f.player.listener().onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(9_000L),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        runCurrent()
        assertEquals(
            listOf<Message>(PlaybackCommand(action = PlaybackAction.SEEK, positionMs = 9_000L, senderId = "local")),
            f.transport.sent,
        )
        val guestDiagnostics = DiagnosticsLog.entries.value.count { it.contains("гость: перемотка → 9000 мс") }
        assertEquals(1, guestDiagnostics)

        RemoteControlGuard.markRemoteChange(12_000L, RemoteControlGuard.Kind.SEEK)
        f.player.listener().onPositionDiscontinuity(
            positionInfo(9_000L),
            positionInfo(12_000L),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        runCurrent()
        assertEquals("suppressed seek must not send", 1, f.transport.sent.size)
        assertEquals(1, DiagnosticsLog.entries.value.count { it.contains("гость: перемотка") })

        f.connection.setPeerForTest(null)
        f.player.listener().onPositionDiscontinuity(
            positionInfo(12_000L),
            positionInfo(15_000L),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        runCurrent()
        assertEquals("disallowed media seek must not send", 1, f.transport.sent.size)
        assertEquals(1, DiagnosticsLog.entries.value.count { it.contains("гость: перемотка") })
        job.cancelAndJoin()
    }

    @Test
    fun `host seek publishes anchor at new position and logs`() = runTest {
        val f = fixture(host = true)
        f.player.playWhenReady = true
        f.player.activePrepared(prepared = true)
        val job = startBind(f)

        f.player.listener().onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(8_000L),
            Player.DISCONTINUITY_REASON_AUTO_TRANSITION,
        )
        runCurrent()
        assertTrue(f.transport.sent.isEmpty())
        assertTrue(DiagnosticsLog.entries.value.isEmpty())

        f.player.listener().onPositionDiscontinuity(
            positionInfo(0L),
            positionInfo(7_000L),
            Player.DISCONTINUITY_REASON_SEEK,
        )
        runCurrent()
        assertEquals(
            listOf<Message>(PlaybackAnchorMessage(positionMs = 7_000L, hostTimeNanos = 100L, playing = true)),
            f.transport.sent,
        )
        assertEquals(1, DiagnosticsLog.entries.value.count { it.contains("хост: перемотка → 7000 мс") })
        job.cancelAndJoin()
    }

    @Test
    fun `ended playback restarts connected host and publishes restart`() = runTest {
        val f = fixture(host = true)
        f.player.playbackState = Player.STATE_ENDED
        f.player.activePrepared(prepared = true)
        val job = startBind(f)

        f.player.listener().onPlaybackStateChanged(Player.STATE_READY)
        runCurrent()
        assertEquals(0, f.player.playCalls)
        assertTrue(f.transport.sent.isEmpty())

        f.player.listener().onPlaybackStateChanged(Player.STATE_ENDED)
        runCurrent()
        assertEquals(listOf(0L), f.player.seekCalls)
        assertEquals(1, f.player.playCalls)
        assertEquals(
            listOf<Message>(PlaybackAnchorMessage(positionMs = 0L, hostTimeNanos = 100L, playing = true)),
            f.transport.sent,
        )
        job.cancelAndJoin()
    }

    @Test
    fun `ended playback connected guest waits while disconnected host restarts locally`() = runTest {
        val guest = fixture(host = false)
        guest.player.playbackState = Player.STATE_ENDED
        guest.player.activePrepared(prepared = true)
        val guestJob = startBind(guest)
        guest.player.listener().onPlaybackStateChanged(Player.STATE_ENDED)
        runCurrent()
        assertTrue("connected guest waits for host at end", guest.player.seekCalls.isEmpty() && guest.player.playCalls == 0)
        assertTrue(guest.transport.sent.isEmpty())
        guestJob.cancelAndJoin()

        val host = fixture(host = true, connected = false)
        host.player.playbackState = Player.STATE_ENDED
        host.player.activePrepared(prepared = true)
        val hostJob = startBind(host)
        host.player.listener().onPlaybackStateChanged(Player.STATE_ENDED)
        runCurrent()
        assertEquals("disconnected host restarts from zero", listOf(0L), host.player.seekCalls)
        assertEquals(1, host.player.playCalls)
        assertTrue("disconnected host must not publish restart", host.transport.sent.isEmpty())
        hostJob.cancelAndJoin()
    }

    @Test
    fun `cancelled dispatcher send does not arm local pause hold`() = runTest {
        var holdCalls = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { _, _ -> throw CancellationException("stop") },
            noteLocalChange = {},
            holdLocalPause = { holdCalls += 1 },
        )
        dispatcher.dispatch(
            playWhenReady = false,
            audioInterruptionPause = true,
            mediaAllowed = true,
            positionMs = { 100L },
        )
        runCurrent()
        assertEquals(0, holdCalls)
    }

    private fun setRole(connection: ConnectionManager, host: Boolean) {
        val field = ConnectionManager::class.java.getDeclaredField("roleOfSession").apply { isAccessible = true }
        field.set(connection, if (host) Role.HOST else Role.GUEST)
    }

    @Suppress("UNCHECKED_CAST")
    private fun ConnectionManager.setPeerForTest(info: DeviceInfo?) {
        val field = ConnectionManager::class.java.getDeclaredField("_peer").apply { isAccessible = true }
        (field.get(this) as MutableStateFlow<DeviceInfo?>).value = info
    }
}

/** Test-only seam: puts a proxy ExoPlayer into the process-wide PlaybackController state. */
private object PlaybackSeam {
    private val instanceField = PlaybackController::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val tokenField = PlaybackController::class.java.getDeclaredField("nextPlayerToken").apply { isAccessible = true }
    private val readinessField = PlaybackController::class.java.getDeclaredField("readiness").apply { isAccessible = true }
    private val preparedField = PlaybackController::class.java.getDeclaredField("_preparedContent").apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    fun activate(player: ExoPlayer?, preparedUri: String?, generation: Long) {
        val token = if (player == null) 0L else 1L
        tokenField.setLong(null, token)
        instanceField.set(null, player)
        val readiness = readinessField.get(null) as MediaReadinessTracker
        readiness.activatePlayer(token)
        val prepared = preparedField.get(null) as MutableStateFlow<PlaybackController.PreparedContent?>
        if (player != null && preparedUri != null) {
            val request = checkNotNull(readiness.submit(token, preparedUri, generation))
            readiness.onPlaybackStateChanged(
                playerToken = token,
                reportedState = Player.STATE_READY,
                actualState = Player.STATE_READY,
                currentMediaId = request.mediaId,
                released = false,
            )
            prepared.value = PlaybackController.PreparedContent(preparedUri, generation)
        } else {
            prepared.value = null
        }
    }

    fun clear() {
        val oldToken = tokenField.getLong(null)
        instanceField.set(null, null)
        tokenField.setLong(null, 0L)
        val readiness = readinessField.get(null) as MediaReadinessTracker
        readiness.retirePlayer(oldToken)
        @Suppress("UNCHECKED_CAST")
        (preparedField.get(null) as MutableStateFlow<PlaybackController.PreparedContent?>).value = null
    }
}
