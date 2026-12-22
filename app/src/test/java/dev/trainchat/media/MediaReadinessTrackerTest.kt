package dev.trainchat.media

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaReadinessTrackerTest {

    @Test
    fun `submitted item is not ready until active player reports ready for the exact request`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val request = checkNotNull(tracker.submit(1L, "content://video/a", 7L))

        assertFalse(tracker.isReady(1L, "content://video/a", 7L))
        assertNull(tracker.readyContent(1L))
        assertEquals(request, tracker.submittedRequest(1L))

        // A stale READY callback from before the item actually became ready is ignored.
        assertNull(
            tracker.onPlaybackStateChanged(
                playerToken = 1L,
                reportedState = Player.STATE_READY,
                actualState = Player.STATE_BUFFERING,
                currentMediaId = request.mediaId,
                released = false,
            ),
        )
        assertFalse(tracker.isReady(1L, "content://video/a", 7L))

        val ready = tracker.onPlaybackStateChanged(
            playerToken = 1L,
            reportedState = Player.STATE_READY,
            actualState = Player.STATE_READY,
            currentMediaId = request.mediaId,
            released = false,
        )
        assertNotNull(ready)
        assertTrue(tracker.isReady(1L, "content://video/a", 7L))
        assertFalse(tracker.isReady(1L, "content://video/a", 8L))
        assertFalse(tracker.isReady(1L, "content://video/b", 7L))
    }

    @Test
    fun `callbacks from a retired player are ignored`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val old = checkNotNull(tracker.submit(1L, "content://video/a", 1L))
        tracker.retirePlayer(1L)
        tracker.activatePlayer(2L)

        assertNull(
            tracker.onPlaybackStateChanged(
                playerToken = 1L,
                reportedState = Player.STATE_READY,
                actualState = Player.STATE_READY,
                currentMediaId = old.mediaId,
                released = false,
            ),
        )
        tracker.onPlayerError(1L)
        assertFalse(tracker.isReady(1L, "content://video/a", 1L))
        assertFalse(tracker.hasFailed(2L))
        assertNull(tracker.submit(1L, "content://video/a", 1L))
    }

    @Test
    fun `replacement invalidates ready and ignores callbacks for the replaced item`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val first = checkNotNull(tracker.submit(1L, "content://video/a", 1L))
        tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, first.mediaId, false)
        assertTrue(tracker.isReady(1L, "content://video/a", 1L))

        val second = checkNotNull(tracker.submit(1L, "content://video/a", 2L))
        assertFalse(tracker.isReady(1L, "content://video/a", 1L))
        assertNull(
            tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, first.mediaId, false),
        )
        assertFalse(tracker.isReady(1L, "content://video/a", 2L))

        tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, second.mediaId, false)
        assertTrue(tracker.isReady(1L, "content://video/a", 2L))
    }

    @Test
    fun `error clears readiness and retry requires a fresh ready callback`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val request = checkNotNull(tracker.submit(1L, "content://video/a", 1L))
        tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)

        tracker.onPlayerError(1L)
        assertNull(tracker.readyContent(1L))
        assertTrue(tracker.hasFailed(1L))

        assertNotNull(tracker.retry(1L))
        assertFalse(tracker.hasFailed(1L))
        assertFalse(tracker.isReady(1L, "content://video/a", 1L))
        tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)
        assertTrue(tracker.isReady(1L, "content://video/a", 1L))
    }

    @Test
    fun `media item transition to an unrelated item clears readiness`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val request = checkNotNull(tracker.submit(1L, "content://video/a", 1L))
        tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)

        tracker.onMediaItemTransition(1L, "another-item")
        assertNull(tracker.readyContent(1L))
        assertFalse(tracker.isReady(1L, "content://video/a", 1L))
    }
}
