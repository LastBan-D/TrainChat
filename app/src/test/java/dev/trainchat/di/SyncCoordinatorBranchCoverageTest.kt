package dev.trainchat.di

import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.RoomTransport
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.connect.SessionHistory
import dev.trainchat.connect.startLoopback
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.Message
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Pong
import dev.trainchat.sync.SyncEngine
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Behavioral branch coverage for the app-level playback synchronization coordinator. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncCoordinatorBranchCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val scheduler = TestCoroutineScheduler()
    private lateinit var scope: CoroutineScope
    private lateinit var fixture: Fixture

    @Before
    fun setUp() {
        val main = StandardTestDispatcher(scheduler)
        Dispatchers.setMain(main)
        scope = CoroutineScope(SupervisorJob() + main)
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        SettingsStore.init(context)
        SettingsStore.powerSaving = false
        MovieSelectionStore.clear()
        resetPlayerState()
        // Intentionally keeps the ExoPlayer instance alive: release() on a paused
        // Robolectric Looper can deadlock, and scopes are cancelled in tearDown.
        PlaybackController.get(context)
    }

    @After
    fun tearDown() {
        if (::fixture.isInitialized) {
            fixture.sync.stop()
            fixture.connection.disconnect()
            fixture.coordinatorScope.cancel()
        }
        scope.cancel()
        MovieSelectionStore.clear()
        SettingsStore.powerSaving = false
        resetPlayerState()
        // The sandbox ends with this class: an unreleased ExoPlayer is torn down by
        // Robolectric and a stale instance makes the next class's release() hang.
        PlaybackController.release()
        Dispatchers.resetMain()
    }

    private fun resetPlayerState() {
        PlaybackController.peek()?.let { player ->
            player.clearMediaItems()
            player.playWhenReady = false
            player.setPlaybackSpeed(1f)
        }
        // Drain ExoPlayer events posted to the paused Robolectric main looper;
        // otherwise a later PlaybackController.release() blocks forever.
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun createFixture(host: Boolean, startConnected: Boolean = true, observe: Boolean = true): Fixture {
        val coordinatorScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        val transport = SwitchableTransport(coordinatorScope)
        val connection = ConnectionManager(
            context = context,
            scope = coordinatorScope,
            deviceName = "Test",
            transport = transport,
            localDeviceId = "local",
            identity = SoftwareDeviceIdentity,
            localMedia = { MovieSelectionStore.info.value },
            requireApproval = false,
            openLink = { _ -> kotlinx.coroutines.awaitCancellation() },
            sessionHistory = SessionHistory.None,
        )
        val incoming = MutableSharedFlow<Message>(extraBufferCapacity = 32)
        val sent = Channel<Message>(Channel.UNLIMITED)
        val syncTransport = object : RoomTransport {
            override val incoming: Flow<Message> = incoming
            override suspend fun send(message: Message) {
                sent.trySend(message)
            }
        }
        val sync = SyncEngine(
            transport = syncTransport,
            scope = coordinatorScope,
            isHost = { connection.isHost },
            clockNanos = { 0L },
            audioOffsetMs = { 0L },
            powerSaving = { SettingsStore.powerSaving },
            playbackActiveProvider = null,
            localId = { "local" },
            signCommand = { it },
        )
        val coordinator = SyncCoordinator(coordinatorScope, connection, sync)
        if (host) {
            connection.startLoopback(port = 0, bindHost = "127.0.0.1")
        } else {
            connection.join(
                PairingPayload(
                    port = 8988,
                    pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
                    displayName = "Зал",
                    hostAddress = "127.0.0.1",
                ),
            )
        }
        scheduler.runCurrent()
        sync.start()
        if (observe) coordinator.start()
        if (startConnected) connection.setStatusForTest(ConnectionStatus.Connected)
        scheduler.runCurrent()
        fixture = Fixture(coordinatorScope, connection, sync, transport, incoming, sent, coordinator)
        return fixture
    }

    private fun runCurrent() = scheduler.runCurrent()

    @Test
    fun `guest rejects an ineligible remote anchor and restores normal playback speed`() {
        val f = createFixture(host = false)
        val player = PlaybackController.get(context)
        player.setPlaybackSpeed(1.4f)
        assertTrue(f.incoming.tryEmit(PlaybackAnchorMessage(12_000L, 0L, playing = true)))
        runCurrent()

        assertNull("unverified media must invalidate remote anchor", f.sync.remoteAnchor.value)
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `host ignores disallowed guest playback commands and keeps normal speed`() {
        val f = createFixture(host = true)
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/a"))
        player.setPlaybackSpeed(1.3f)

        assertTrue(f.incoming.tryEmit(PlaybackCommand(PlaybackAction.PLAY, 1_000L, senderId = "stranger")))
        runCurrent()
        assertTrue(f.incoming.tryEmit(PlaybackCommand(PlaybackAction.SEEK, 5_000L, senderId = null)))
        runCurrent()
        assertTrue(f.incoming.tryEmit(PlaybackCommand(PlaybackAction.PAUSE, 0L, senderId = "peer")))
        runCurrent()

        assertNull("unauthorized commands must not leave a remote anchor", f.sync.remoteAnchor.value)
        assertEquals("host speed is not forced by disallowed commands", 1.3f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `sync loop waits for connection then handles player without media`() {
        val f = createFixture(host = false, startConnected = false)
        val player = PlaybackController.get(context)
        player.setPlaybackSpeed(1.6f)
        runCurrent()
        assertEquals("sync loop must wait for Connected before touching playback", 1.6f, player.playbackParameters.speed, 0.001f)
        assertNull("no anchor published while idle", f.receivedAnchorOrNull())

        f.connection.setStatusForTest(ConnectionStatus.Connected)
        runCurrent()
        scheduler.advanceTimeBy(10_001L)
        runCurrent()
        assertNull("player without a media item publishes no anchor", f.receivedAnchorOrNull())

        player.setMediaItem(MediaItem.fromUri("content://movie/b"))
        scheduler.advanceTimeBy(10_001L)
        runCurrent()
        assertEquals("guest applies ineligible media by resetting speed", 1f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `host sync loop invalidates remote anchor when local media is not allowed`() {
        val f = createFixture(host = true)
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/c"))
        assertTrue(f.incoming.tryEmit(PlaybackAnchorMessage(8_000L, 0L, playing = true)))
        runCurrent()
        scheduler.advanceTimeBy(1_001L)
        runCurrent()
        assertTrue("host loop must not publish an anchor without allowed media", f.sent.isEmpty)

        SettingsStore.powerSaving = true
        scheduler.advanceTimeBy(40_001L)
        runCurrent()
        assertTrue(f.sent.isEmpty)
    }

    @Test
    fun `first pong reapplies remote state for a player with media`() {
        val f = createFixture(host = false)
        val player = PlaybackController.get(context)
        player.setPlaybackSpeed(1.25f)
        player.setMediaItem(MediaItem.fromUri("content://movie/pong"))
        f.sync.setPlaybackActive(true)
        runCurrent()
        val ping = f.sent.tryReceive().getOrThrow()
        assertTrue("guest must emit a ping before a pong", ping is Ping)
        assertTrue(f.incoming.tryEmit(Pong(nonce = (ping as Ping).nonce, receivedAtNanos = 0L, sentAtNanos = 0L)))
        runCurrent()

        assertTrue("first valid pong must advance pong count", f.sync.pongCount.value > 0)
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `movie context changes invalidate remote anchor and restore guest speed`() {
        val f = createFixture(host = false)
        val player = PlaybackController.get(context)
        player.setPlaybackSpeed(1.7f)
        MovieSelectionStore.select(
            android.net.Uri.parse("content://movie/context"),
            "A",
            MediaInfo(name = "A", sha256 = "a".repeat(64)),
            "rev-1",
        )
        runCurrent()
        MovieSelectionStore.setContentRevision("rev-2")
        runCurrent()
        MovieSelectionStore.setInfo(MediaInfo(name = "A", sha256 = "b".repeat(64)))
        runCurrent()
        MovieSelectionStore.setContentRevision(null)
        runCurrent()
        MovieSelectionStore.clear()
        runCurrent()

        assertEquals(1f, player.playbackParameters.speed, 0.001f)
        assertNull(f.sync.remoteAnchor.value)
    }

    @Test
    fun `playback intent reflects media item play when ready and ended state`() {
        val player = PlaybackController.get(context)
        assertFalse(playbackIntent(player))
        player.setMediaItem(MediaItem.fromUri("content://movie/intent"))
        assertFalse(playbackIntent(player))
        player.playWhenReady = true
        assertFalse("idle player is not playing", player.isPlaying)
        assertTrue("intent is based on playWhenReady, not buffered frames", playbackIntent(player))
    }

    @Test
    fun `guest drops previous speed correction when seeking to a paused anchor`() {
        val f = createFixture(host = false, observe = false)
        val player = PlaybackController.get(context)
        player.setPlaybackSpeed(1.03f)
        assertTrue(f.incoming.tryEmit(PlaybackAnchorMessage(800L, 0L, playing = false)))
        runCurrent()
        assertEquals(800L, f.sync.correctionFor(0L)?.seekToMs)
        f.coordinator.applyPositionCorrection(player)
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `power saving cancels prior speed correction only after clock calibration`() {
        SettingsStore.powerSaving = true
        val f = createFixture(host = false, observe = false)
        val player = PlaybackController.get(context)
        player.setPlaybackSpeed(1.03f)
        f.sync.setPlaybackActive(true)
        assertTrue(f.incoming.tryEmit(PlaybackAnchorMessage(80L, 0L, playing = true)))
        runCurrent()
        f.coordinator.applyPositionCorrection(player)
        assertEquals(1.03f, player.playbackParameters.speed, 0.001f)

        val ping = f.sent.tryReceive().getOrThrow() as Ping
        assertTrue(f.incoming.tryEmit(Pong(nonce = ping.nonce, receivedAtNanos = 0L, sentAtNanos = 0L)))
        runCurrent()
        assertEquals(80L, f.sync.errorMsFor(player.currentPosition))
        f.coordinator.applyPositionCorrection(player)
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `speed correction expires halfway through an eight second anchor gap`() {
        SettingsStore.powerSaving = true
        val f = createFixture(host = false, observe = false)
        val player = PlaybackController.get(context)
        f.sync.setPlaybackActive(true)
        runCurrent()
        val ping = f.sent.tryReceive().getOrThrow() as Ping
        assertTrue(f.incoming.tryEmit(Pong(nonce = ping.nonce, receivedAtNanos = 0L, sentAtNanos = 0L)))
        assertTrue(f.incoming.tryEmit(PlaybackAnchorMessage(100L, 0L, playing = true)))
        runCurrent()
        f.coordinator.applyPositionCorrection(player)
        scheduler.advanceTimeBy(3_999L)
        assertEquals(1.025f, player.playbackParameters.speed, 0.001f)
        scheduler.advanceTimeBy(1L)
        runCurrent()
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
        scheduler.advanceTimeBy(4_000L)
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
    }

    @Test
    fun `repeated correction cannot extend the current four second speed window`() {
        val f = createFixture(host = false, observe = false)
        val player = PlaybackController.get(context)
        f.sync.setPlaybackActive(true)
        runCurrent()
        val ping = f.sent.tryReceive().getOrThrow() as Ping
        assertTrue(f.incoming.tryEmit(Pong(nonce = ping.nonce, receivedAtNanos = 0L, sentAtNanos = 0L)))
        assertTrue(f.incoming.tryEmit(PlaybackAnchorMessage(100L, 0L, playing = true)))
        runCurrent()
        f.coordinator.applyPositionCorrection(player)
        runCurrent()
        scheduler.advanceTimeBy(3_000L)
        f.coordinator.applyPositionCorrection(player)
        runCurrent()
        assertEquals(1.025f, player.playbackParameters.speed, 0.001f)
        scheduler.advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
    }

    private fun Fixture.receivedAnchorOrNull(): PlaybackAnchorMessage? {
        val anchor = generateSequence { sent.tryReceive().getOrNull() }
            .filterIsInstance<PlaybackAnchorMessage>()
            .firstOrNull()
        return anchor
    }

    private class Fixture(
        val coordinatorScope: CoroutineScope,
        val connection: ConnectionManager,
        val sync: SyncEngine,
        val transport: SwitchableTransport,
        val incoming: MutableSharedFlow<Message>,
        val sent: Channel<Message>,
        val coordinator: SyncCoordinator,
    )
}
