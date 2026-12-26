package dev.trainchat.media

import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Branch coverage for readiness state transitions and ignored stale callbacks. */
class MediaReadinessTrackerBranchCoverageTest {

    @Test
    fun `submit is rejected before a player is activated`() {
        val tracker = MediaReadinessTracker()

        assertNull("zero token without an active player is rejected", tracker.submit(0L, "content://video/a", 1L))
        assertNull(tracker.submittedRequest(0L))
        assertNull(tracker.readyContent(0L))
        assertFalse(tracker.isReady(0L, "content://video/a", 1L))
        assertFalse(tracker.hasFailed(0L))
        assertNull(tracker.retry(0L))
    }

    @Test
    fun `callbacks without a submission and retirement clear errors`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(7L)

        assertNull(
            tracker.onPlaybackStateChanged(7L, Player.STATE_READY, Player.STATE_READY, "any", false),
        )
        tracker.onPlayerError(7L)
        assertFalse("error without a submission has no failed request", tracker.hasFailed(7L))
        assertNull("retry without a submission returns null", tracker.retry(7L))
        tracker.onMediaItemTransition(7L, "any")

        val request = checkNotNull(tracker.submit(7L, "content://video/a", 1L))
        assertEquals(request, tracker.submittedRequest(7L))
        tracker.onPlayerError(7L)
        assertTrue(tracker.hasFailed(7L))
        tracker.retirePlayer(7L)
        assertFalse(tracker.hasFailed(7L))
        assertNull(tracker.readyContent(7L))
        tracker.retirePlayer(99L)
        assertNull(tracker.submit(7L, "content://video/a", 1L))
        assertNull(tracker.submittedRequest(7L))
        assertFalse(tracker.hasFailed(request.playerToken))
    }

    @Test
    fun `submitted and ready queries reject tokens from other players`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(3L)
        val request = checkNotNull(tracker.submit(3L, "content://video/a", 5L))
        tracker.onPlaybackStateChanged(3L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)

        assertNull("submitted request is bound to player token", tracker.submittedRequest(4L))
        assertNull("ready content is bound to player token", tracker.readyContent(4L))
        assertFalse("isReady rejects a foreign player", tracker.isReady(4L, "content://video/a", 5L))
        assertFalse("hasFailed rejects a foreign player", tracker.hasFailed(4L))

        tracker.activatePlayer(4L)
        assertNull("new active player has no ready content", tracker.readyContent(4L))
        assertNull("previous player's submission is not visible", tracker.submittedRequest(3L))
        assertFalse(tracker.hasFailed(4L))
    }

    @Test
    fun `isReady requires the exact uri and content generation`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val request = checkNotNull(tracker.submit(1L, "content://video/a", 2L))
        tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)

        assertTrue(tracker.isReady(1L, "content://video/a", 2L))
        assertFalse(tracker.isReady(1L, null, 2L))
        assertFalse(tracker.isReady(1L, "content://video/b", 2L))
        assertFalse(tracker.isReady(1L, "content://video/a", 3L))
    }

    @Test
    fun `released player callback still returns previously ready content`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val request = checkNotNull(tracker.submit(1L, "content://video/a", 1L))
        val ready = checkNotNull(
            tracker.onPlaybackStateChanged(1L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false),
        )

        val reported = tracker.onPlaybackStateChanged(
            1L,
            Player.STATE_IDLE,
            Player.STATE_IDLE,
            request.mediaId,
            released = true,
        )
        assertEquals(ready, reported)
        assertTrue(tracker.isReady(1L, "content://video/a", 1L))
    }

    @Test
    fun `error while no submission exists does not mark a valid player as failed`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(2L)
        tracker.submit(2L, "content://video/a", 1L)
        val request = checkNotNull(tracker.submittedRequest(2L))
        tracker.onPlaybackStateChanged(2L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)

        tracker.onPlayerError(1L)
        assertFalse(tracker.hasFailed(2L))
        assertTrue(tracker.isReady(2L, "content://video/a", 1L))
    }

    @Test
    fun `transition to the submitted media id keeps readiness`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(5L)
        val request = checkNotNull(tracker.submit(5L, "content://video/a", 4L))
        tracker.onPlaybackStateChanged(5L, Player.STATE_READY, Player.STATE_READY, request.mediaId, false)

        tracker.onMediaItemTransition(5L, request.mediaId)
        assertTrue(tracker.isReady(5L, "content://video/a", 4L))
        tracker.onMediaItemTransition(5L, null)
        assertNull(tracker.readyContent(5L))
    }

    @Test
    fun `retry returns the submitted request and clears the error flag`() {
        val tracker = MediaReadinessTracker()
        tracker.activatePlayer(1L)
        val request = checkNotNull(tracker.submit(1L, "content://video/a", 1L))
        tracker.onPlayerError(1L)
        assertTrue(tracker.hasFailed(1L))

        assertEquals(request, tracker.retry(1L))
        assertFalse(tracker.hasFailed(1L))
        assertNull(tracker.readyContent(1L))
        assertNotNull(tracker.submittedRequest(1L))
    }
}
