package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.SettingsStore
import dev.trainchat.proto.MediaInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for submit, retry, identity-aware resume and media session creation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackControllerCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        SettingsStore.init(context)
        MovieSelectionStore.clear()
        PlaybackController.release()
    }

    @After
    fun tearDown() {
        MovieSelectionStore.clear()
        PlaybackController.release()
    }

    @Test
    fun `submit rejects a released player instance`() {
        val old = PlaybackController.get(context)
        PlaybackController.release()
        val current = PlaybackController.get(context)

        assertFalse("released player must not accept submissions", PlaybackController.submit(old, "content://a", 1L))
        assertSame(current, PlaybackController.peek())
    }

    @Test
    fun `submit clamps negative starts and restores short resume offsets`() {
        val player = PlaybackController.get(context)

        assertTrue(PlaybackController.submit(player, "content://a", 1L, title = "  ", startPositionMs = -500L))
        assertEquals(0L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals("content://a", player.currentMediaItem?.localConfiguration?.uri?.toString())

        assertTrue(PlaybackController.submit(player, "content://b", 2L, title = "Movie B", startPositionMs = 3_000L))
        assertEquals(3_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(3_000L, player.currentPosition)

        assertTrue(PlaybackController.submit(player, "content://c", 3L, startPositionMs = 12_000L))
        assertEquals(12_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(12_000L, player.currentPosition)
    }

    @Test
    fun `retry requires an existing submitted item on the active player`() {
        val player = PlaybackController.get(context)
        assertFalse("retry without a submission is rejected", PlaybackController.retry(player))
        assertTrue(PlaybackController.submit(player, "content://a", 1L))
        assertTrue("retry of a submitted item succeeds", PlaybackController.retry(player))
        assertNull(PlaybackController.preparedContent.value)
        assertFalse(PlaybackController.playbackError.value)
        assertFalse(PlaybackController.isPreparedFor(player, "content://a", 1L))
    }

    @Test
    fun `isPreparedFor rejects null uri null player and wrong generation`() {
        val player = PlaybackController.get(context)
        assertFalse(PlaybackController.isPreparedFor(null, "content://a", 1L))
        assertFalse(PlaybackController.isPreparedFor(player, null, 1L))
        assertTrue(PlaybackController.submit(player, "content://a", 1L))
        assertFalse(PlaybackController.isPreparedFor(player, "content://a", 2L))
        assertFalse(PlaybackController.isPreparedFor(player, "content://b", 1L))
    }

    @Test
    fun `mediaSession is created once for the active player`() {
        val session = PlaybackController.mediaSession(context)
        assertSame(session, PlaybackController.mediaSession(context))
        val player = PlaybackController.get(context)
        player.setMediaItem(MediaItem.fromUri("content://private/movie"))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertEquals("TrainChat", session.player.mediaMetadata.title)
        assertNull(session.player.mediaMetadata.artworkData)
        assertNull(checkNotNull(session.player.currentMediaItem).localConfiguration)
        session.player.play()
        assertTrue(player.playWhenReady)
        session.player.pause()
        assertFalse(player.playWhenReady)
    }

    @Test
    fun `release preserves resume when the submitted item has no duration`() {
        val player = PlaybackController.get(context)
        val uri = Uri.parse("content://document/resume")
        val sha = "a".repeat(64)
        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), "rev-1")
        assertTrue(
            PlaybackController.submit(
                player = player,
                uri = uri.toString(),
                contentGeneration = MovieSelectionStore.contentGeneration.value,
                contentRevision = "rev-1",
                sha256 = "  $sha  ",
            ),
        )
        SettingsStore.setResumePosition(uri.toString(), 45_000L, "rev-1", sha)

        PlaybackController.release()

        assertEquals(
            "unknown duration must preserve the submitted identity slot",
            45_000L,
            SettingsStore.resumePosition(uri.toString(), "rev-1", sha),
        )
    }

    @Test
    fun `release preserves the last submitted slot when selection changed away and duration is unknown`() {
        val player = PlaybackController.get(context)
        val submitted = Uri.parse("content://document/submitted")
        val other = Uri.parse("content://document/other")
        val sha = "b".repeat(64)
        MovieSelectionStore.select(submitted, "Submitted", MediaInfo(sha256 = sha), "rev-1")
        assertTrue(
            PlaybackController.submit(
                player = player,
                uri = submitted.toString(),
                contentGeneration = MovieSelectionStore.contentGeneration.value,
                contentRevision = "rev-1",
                sha256 = sha,
            ),
        )
        MovieSelectionStore.select(other, "Other", MediaInfo(sha256 = "c".repeat(64)), "rev-2")
        SettingsStore.setResumePosition(submitted.toString(), 10_000L, "rev-1", sha)

        PlaybackController.release()

        assertEquals(
            "unknown duration must preserve the old identity slot even after selection moves away",
            10_000L,
            SettingsStore.resumePosition(submitted.toString(), "rev-1", sha),
        )
    }

    @Test
    fun `release preserves the selected slot when nothing was submitted`() {
        val player = PlaybackController.get(context)
        val uri = Uri.parse("content://document/selected-only")
        MovieSelectionStore.select(uri, "Selected", MediaInfo(sha256 = "d".repeat(64)), "rev-1")
        player.setMediaItem(MediaItem.fromUri(uri))
        SettingsStore.setResumePosition(uri.toString(), 7_000L, "rev-1", "d".repeat(64))

        PlaybackController.release()

        assertEquals(
            "no player binding means no resume write",
            7_000L,
            SettingsStore.resumePosition(uri.toString(), "rev-1", "d".repeat(64)),
        )
    }
}
