package dev.trainchat.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.RemoteControlGuard
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.sync.MAX_POSITION_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SyncCoordinatorTest {

    @Test
    fun `only one withdrawal between ready films and only guest requests an anchor`() {
        for (host in listOf(true, false)) {
            val state = MediaAdvertisement()
            val a = MediaInfo(name = "A")
            val b = MediaInfo(name = "B")
            assertEquals(a, state.next(true, a, host, "local")?.media)
            val withdrawn = checkNotNull(state.next(false, b, host, "local"))
            assertNull(withdrawn.media)
            assertFalse(withdrawn.requestAnchor)
            assertNull(state.next(false, null, host, "local"))
            val ready = checkNotNull(state.next(true, b, host, "local"))
            assertEquals(b, ready.media)
            assertEquals(!host, ready.requestAnchor)
        }
    }

    @Test
    fun `failed command clears suppression for the next local seek`() {
        RemoteControlGuard.markRemoteChange(123L)
        assertFalse(applyRemoteCommand(PlaybackAction.SEEK) { error("player unavailable") })
        assertFalse(RemoteControlGuard.shouldSuppress(123L))
    }

    @Test
    fun `max sync position uses known duration bounded by protocol limit`() {
        assertEquals(120_000L, maxSyncPosition(120_000L))
        assertEquals(MAX_POSITION_MS, maxSyncPosition(0L))
        assertEquals(MAX_POSITION_MS, maxSyncPosition(-1L))
        assertEquals(MAX_POSITION_MS, maxSyncPosition(MAX_POSITION_MS + 1L))
    }

    @Test
    fun `command position is clamped to the media duration`() {
        assertEquals(0L, clampSyncCommandPosition(-10L, 60_000L))
        assertEquals(30_000L, clampSyncCommandPosition(30_000L, 60_000L))
        assertEquals(60_000L, clampSyncCommandPosition(90_000L, 60_000L))
    }

    @Test
    fun `seek publishes clamped target instead of stale player position`() {
        assertEquals(
            90_000L,
            publishedSyncPosition(
                action = PlaybackAction.SEEK,
                safePosition = 90_000L,
                currentPositionMs = 10_000L,
                maxPositionMs = 120_000L,
            ),
        )
        assertEquals(
            120_000L,
            publishedSyncPosition(
                action = PlaybackAction.PLAY,
                safePosition = 30_000L,
                currentPositionMs = 150_000L,
                maxPositionMs = 120_000L,
            ),
        )
        assertEquals(
            5_000L,
            publishedSyncPosition(
                action = PlaybackAction.PAUSE,
                safePosition = 30_000L,
                currentPositionMs = 5_000L,
                maxPositionMs = 120_000L,
            ),
        )
    }

    @Test
    fun `media sync requires prepared player and matching peer metadata`() {
        val local = MediaInfo(name = "film.mp4", sizeBytes = 100L, durationMs = 5_000L, sha256 = "a".repeat(64))

        assertFalse("unprepared player must not sync", syncMediaAllowed(false, local, local))
        assertFalse("missing local media must not sync", syncMediaAllowed(true, null, local))
        assertFalse("missing remote media must not sync", syncMediaAllowed(true, local, null))
        assertFalse(
            "different confirmed hashes must not sync",
            syncMediaAllowed(true, local, local.copy(sha256 = "b".repeat(64))),
        )
        assertTrue("confirmed equal content may sync", syncMediaAllowed(true, local, local.copy()))
    }

    @Test
    fun `active player is dropped on release or replacement`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PlaybackController.release()
        val first = PlaybackController.get(context)

        assertSame(first, resolveActivePlayer(first, first))
        assertNull(resolveActivePlayer(first, null))
        assertNull(resolveActivePlayer(null, first))

        PlaybackController.release()
        val next = PlaybackController.get(context)
        assertNull("replacement instance drops old tracked player", resolveActivePlayer(first, next))
        assertSame(next, resolveActivePlayer(next, next))
        PlaybackController.release()
    }
}
