package dev.trainchat.di

import android.content.Context
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.RoomTransport
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.Message
import dev.trainchat.sync.SyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Behavioral coverage for background pause decisions and lifecycle wiring. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackgroundPauseExtraCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val scheduler = TestCoroutineScheduler()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher(scheduler))
        scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
        PlaybackController.get(context)
    }

    @After
    fun tearDown() {
        scope.cancel()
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

    private fun engine(): SyncEngine = SyncEngine(
        transport = object : RoomTransport {
            override val incoming: Flow<Message> = emptyFlow()
            override suspend fun send(message: Message) = Unit
        },
        scope = scope,
        isHost = { false },
        clockNanos = { 0L },
    )

    @Test
    fun `stop does nothing when setting disabled or player is absent`() {
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/bg"))
        player.playWhenReady = true
        val sync = engine()

        BackgroundPauseController(sync, { player }, { false }).handle(AppLifecycleEvent.STOP)
        assertFalse(sync.backgroundPaused)
        assertTrue("disabled setting must not pause playback", player.playWhenReady)

        BackgroundPauseController(sync, { null }, { true }).handle(AppLifecycleEvent.STOP)
        assertFalse(sync.backgroundPaused)
        assertTrue("missing player must not pause anything", player.playWhenReady)
    }

    @Test
    fun `stop pauses playing player and still marks paused when already paused`() {
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/bg"))
        player.playWhenReady = true
        val sync = engine()
        val controller = BackgroundPauseController(sync, { player }, { true })

        controller.handle(AppLifecycleEvent.STOP)

        assertTrue(sync.backgroundPaused)
        assertFalse("background pause must pause playback", player.playWhenReady)

        sync.backgroundPaused = false
        player.playWhenReady = false
        controller.handle(AppLifecycleEvent.STOP)
        assertTrue("paused player still records background pause", sync.backgroundPaused)
        assertFalse(player.playWhenReady)
    }

    @Test
    fun `start resets background pause without resuming playback`() {
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/bg"))
        player.playWhenReady = false
        val sync = engine()
        sync.backgroundPaused = true
        val controller = BackgroundPauseController(sync, { player }, { true })

        controller.handle(AppLifecycleEvent.START)

        assertFalse(sync.backgroundPaused)
        assertFalse("returning to foreground must not auto-play", player.playWhenReady)
    }

    @Test
    fun `registered observer maps stop and start and ignores other lifecycle events`() {
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://movie/bg"))
        player.playWhenReady = true
        val sync = engine()
        val controller = BackgroundPauseController(sync, { player }, { true })
        val field = BackgroundPauseController::class.java.getDeclaredField("observer").apply {
            isAccessible = true
        }
        val observer = field.get(controller) as LifecycleEventObserver
        controller.start()
        val owner = ProcessLifecycleOwner.get()
        try {
            observer.onStateChanged(owner, Lifecycle.Event.ON_STOP)
            assertTrue(sync.backgroundPaused)
            assertFalse(player.playWhenReady)

            observer.onStateChanged(owner, Lifecycle.Event.ON_START)
            assertFalse(sync.backgroundPaused)

            sync.backgroundPaused = true
            observer.onStateChanged(owner, Lifecycle.Event.ON_PAUSE)
            assertTrue("unrelated lifecycle events must not change pause state", sync.backgroundPaused)
        } finally {
            owner.lifecycle.removeObserver(observer)
        }
    }

    @Test
    fun `graph lifecycle reset and restart leave one observer for each stop action`() {
        val owner = object : androidx.lifecycle.LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        var backgroundChecks = 0
        var joinRejections = 0
        val backgroundPause = BackgroundPauseController(
            sync = engine(),
            player = { null },
            settingEnabled = {
                backgroundChecks += 1
                true
            },
            lifecycle = owner.registry,
        )
        val bindings = AppLifecycleBindings(owner.registry, backgroundPause) { joinRejections += 1 }

        bindings.start()
        bindings.stop()
        bindings.start()
        backgroundChecks = 0
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)

        assertEquals(1, backgroundChecks)
        assertEquals(1, joinRejections)
        bindings.stop()
    }
}
