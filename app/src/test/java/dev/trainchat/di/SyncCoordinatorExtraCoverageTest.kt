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
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.Message
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Role
import dev.trainchat.sync.SyncEngine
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

/** Additional SyncCoordinator branches reachable without prepared media. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncCoordinatorExtraCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val scheduler = TestCoroutineScheduler()
    private lateinit var scope: CoroutineScope
    private val cleanups = mutableListOf<() -> Unit>()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        SettingsStore.init(context)
        SettingsStore.powerSaving = false
        MovieSelectionStore.clear()
        resetPlayerState()
        PlaybackController.get(context)
    }

    @After
    fun tearDown() {
        cleanups.forEach { it() }
        cleanups.clear()
        scope.cancel()
        MovieSelectionStore.clear()
        SettingsStore.powerSaving = false
        resetPlayerState()
        PlaybackController.release()
        Dispatchers.resetMain()
    }

    private fun resetPlayerState() {
        PlaybackController.peek()?.let { player ->
            player.clearMediaItems()
            player.playWhenReady = false
            player.setPlaybackSpeed(1f)
        }
        shadowOf(Looper.getMainLooper()).idle()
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

    private fun fixture(host: Boolean, syncIsHost: Boolean = host, connected: Boolean = true): Fixture {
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
            openLink = { _, _, _ -> kotlinx.coroutines.awaitCancellation() },
            localAddressEntries = { emptyList() },
            sessionHistory = SessionHistory.None,
        )
        if (host) {
            val roleField = ConnectionManager::class.java.getDeclaredField("roleOfSession")
            roleField.isAccessible = true
            roleField.set(connection, Role.HOST)
        }
        connection.setStatusForTest(if (connected) ConnectionStatus.Connected else ConnectionStatus.Hosting)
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
            isHost = { syncIsHost },
            clockNanos = { 0L },
            audioOffsetMs = { 0L },
            powerSaving = { false },
            playbackActiveProvider = null,
            localId = { "local" },
            signCommand = { it },
        )
        val coordinator = SyncCoordinator(coordinatorScope, connection, sync)
        scheduler.runCurrent()
        sync.start()
        coordinator.start()
        scheduler.runCurrent()
        cleanups += {
            sync.stop()
            connection.disconnect()
            coordinatorScope.cancel()
        }
        return Fixture(coordinatorScope, connection, sync, transport, incoming, sent, coordinator)
    }

    private fun SwitchableTransport.emitAnchorRequest() {
        val field = SwitchableTransport::class.java.getDeclaredField("_anchorRequests")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val requests = field.get(this) as MutableSharedFlow<Unit>
        requests.tryEmit(Unit)
    }

    @Test
    fun `guest role command path invalidates anchor and restores normal speed`() {
        val f = fixture(host = false, syncIsHost = true)
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/cmd"))
        player.setPlaybackSpeed(1.5f)

        assertTrue(f.incoming.tryEmit(PlaybackCommand(PlaybackAction.PAUSE, 1_000L, senderId = "peer")))
        scheduler.runCurrent()

        assertEquals(1f, player.playbackParameters.speed, 0.001f)
        assertNull(f.sync.remoteAnchor.value)
    }

    @Test
    fun `host role command without sender is rejected without resetting speed`() {
        val f = fixture(host = true)
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/cmd"))
        player.setPlaybackSpeed(1.4f)

        assertTrue(f.incoming.tryEmit(PlaybackCommand(PlaybackAction.PLAY, 1_000L, senderId = null)))
        scheduler.runCurrent()

        assertEquals("host speed must stay untouched on rejected command", 1.4f, player.playbackParameters.speed, 0.001f)
        assertNull(f.sync.remoteAnchor.value)
    }

    @Test
    fun `applyRemoteState twice keeps active player and invalidates stale media`() {
        val f = fixture(host = false)
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/state"))
        player.setPlaybackSpeed(1.5f)

        kotlinx.coroutines.runBlocking { f.coordinator.applyRemoteState(player) }
        assertEquals(1f, player.playbackParameters.speed, 0.001f)

        player.setPlaybackSpeed(1.3f)
        kotlinx.coroutines.runBlocking { f.coordinator.applyRemoteState(player) }
        assertEquals(1f, player.playbackParameters.speed, 0.001f)
        assertNull(f.sync.remoteAnchor.value)
    }

    @Test
    fun `playbackIntent ignores ready-to-play player without a media item`() {
        val player = PlaybackController.get(context)
        player.clearMediaItems()
        player.playWhenReady = true
        assertFalse(playbackIntent(player))

        player.setMediaItem(MediaItem.fromUri("content://movie/intent"))
        assertTrue(playbackIntent(player))
        player.playWhenReady = false
        assertFalse(playbackIntent(player))
    }

    @Test
    fun `anchor requests are ignored for guest disconnected host and ineligible media`() {
        val guest = fixture(host = false)
        guest.transport.emitAnchorRequest()
        scheduler.runCurrent()
        assertTrue(guest.sent.isEmpty)

        val disconnectedHost = fixture(host = true, connected = false)
        disconnectedHost.transport.emitAnchorRequest()
        scheduler.runCurrent()
        assertTrue(disconnectedHost.sent.isEmpty)

        val host = fixture(host = true)
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/anchor"))
        host.transport.emitAnchorRequest()
        scheduler.runCurrent()
        assertTrue(host.sent.isEmpty)
    }
}
