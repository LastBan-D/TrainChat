package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.SettingsStore
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaPreparationCoordinatorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SettingsStore.init(context)
        MovieSelectionStore.clear()
        PlaybackController.release()
    }

    @After
    fun tearDown() {
        PlaybackController.release()
        MovieSelectionStore.clear()
    }

    @Test
    fun `coordinator binds selection without Player screen and updates title without restarting`() = runTest {
        val player = PlaybackController.get(context)
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
        ).start()
        runCurrent()

        val uri = Uri.parse("content://test/video")
        val info = MediaInfo(name = "movie.mp4", sizeBytes = 10L, sha256 = "a".repeat(64))
        MovieSelectionStore.select(uri, "movie.mp4", info, "revision-1")
        runCurrent()

        val generation = MovieSelectionStore.contentGeneration.value
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), generation),
            PlaybackController.submittedContent.value,
        )
        val mediaId = player.currentMediaItem?.mediaId
        val frameGeneration = PlaybackController.frameGeneration.value
        player.seekTo(3_000L)

        MovieSelectionStore.update("renamed.mp4", info.copy(name = "renamed.mp4"), "revision-1")
        runCurrent()

        assertEquals("label change must not change content generation", generation, MovieSelectionStore.contentGeneration.value)
        assertEquals("renamed.mp4", player.currentMediaItem?.mediaMetadata?.title)
        assertEquals(3_000L, player.currentPosition)
        assertEquals("label change must preserve media id", mediaId, player.currentMediaItem?.mediaId)
        assertEquals("label change must not reset rendered-frame tracking", frameGeneration, PlaybackController.frameGeneration.value)
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), generation),
            PlaybackController.submittedContent.value,
        )

        MovieSelectionStore.setContentRevision("revision-2")
        runCurrent()

        val replacedGeneration = MovieSelectionStore.contentGeneration.value
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), replacedGeneration),
            PlaybackController.submittedContent.value,
        )
        assertNotEquals("content replacement must submit a new item", mediaId, player.currentMediaItem?.mediaId)
        assertNotEquals(frameGeneration, PlaybackController.frameGeneration.value)
    }

    @Test
    fun `late exact hash restores once without overwriting user seek`() = runTest {
        val player = PlaybackController.get(context)
        val uri = Uri.parse("content://test/late")
        val sha = "a".repeat(64)
        SettingsStore.setResumePosition(uri.toString(), 120_000L, "r", sha)
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = SettingsStore::resumePosition,
            saveResumePositionFor = { _, _, _, _ -> },
        ).start()
        MovieSelectionStore.select(uri, "A", MediaInfo(name = "A"), "r")
        runCurrent()
        testScheduler.advanceTimeBy(11_000)
        MovieSelectionStore.setInfo(MediaInfo(name = "A", sha256 = sha))
        runCurrent()
        assertEquals(120_000L, player.currentPosition)
        player.seekTo(45_000L)
        MovieSelectionStore.setInfo(MediaInfo(name = "renamed", sha256 = sha))
        runCurrent()
        assertEquals(45_000L, player.currentPosition)
    }

    @Test
    fun `sameRevisionReplacementStartsNewContentAtZero`() = runTest {
        val uri = Uri.parse("content://test/replaced-same-rev-${System.nanoTime()}")
        val revision = "d:100|g:1|s:16"
        val sha1 = "a".repeat(64)
        val sha2 = "b".repeat(64)
        PlaybackController.get(context)
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { uriString, rev -> SettingsStore.resumePosition(uriString, rev) },
            saveResumePosition = { uriString, rev, pos -> SettingsStore.setResumePosition(uriString, pos, rev) },
            resumePositionFor = { uriString, rev, sha, migrate ->
                SettingsStore.resumePosition(uriString, rev, sha, migrate)
            },
            saveResumePositionFor = { uriString, rev, sha, pos ->
                SettingsStore.setResumePosition(uriString, pos, rev, sha)
            },
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        val info = MediaInfo(name = "Movie", sizeBytes = 16L, durationMs = 600_000L, sha256 = sha1)
        MovieSelectionStore.select(uri, "Movie", info, revision)
        runCurrent()
        assertEquals(0L, PlaybackController.lastSubmittedStartPositionMs)
        val firstGeneration = MovieSelectionStore.contentGeneration.value

        MovieSelectionStore.setInfo(info.copy(sha256 = sha2))
        runCurrent()

        assertNotEquals(firstGeneration, MovieSelectionStore.contentGeneration.value)
        assertEquals(
            "new content at the same URI/revision and a different SHA must start at zero",
            0L,
            PlaybackController.lastSubmittedStartPositionMs,
        )
        assertEquals(
            "old content position stays under the old confirmed SHA",
            120_000L,
            SettingsStore.resumePosition(uri.toString(), revision, sha1),
        )
        assertEquals(
            "new content has no inherited position",
            0L,
            SettingsStore.resumePosition(uri.toString(), revision, sha2),
        )
    }

    @Test
    fun `revision learned after selection updates binding without restart and saves under revision`() = runTest {
        val player = PlaybackController.get(context)
        val uri = Uri.parse("content://test/revision-learned-${System.nanoTime()}")
        val sha = "c".repeat(64)
        val saves = mutableListOf<Triple<String?, String?, Long>>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { uriString, rev -> SettingsStore.resumePosition(uriString, rev) },
            saveResumePosition = { uriString, rev, pos -> SettingsStore.setResumePosition(uriString, pos, rev) },
            resumePositionFor = { uriString, rev, contentSha, migrate ->
                SettingsStore.resumePosition(uriString, rev, contentSha, migrate)
            },
            saveResumePositionFor = { uriString, rev, contentSha, pos ->
                saves += Triple(rev, contentSha, pos)
                SettingsStore.setResumePosition(uriString, pos, rev, contentSha)
            },
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(
            uri,
            "Fresh",
            MediaInfo(name = "Fresh", sizeBytes = 16L, durationMs = 600_000L, sha256 = sha),
            contentRevision = null,
        )
        runCurrent()
        val mediaId = player.currentMediaItem?.mediaId
        val frameGeneration = PlaybackController.frameGeneration.value
        val generation = MovieSelectionStore.contentGeneration.value

        MovieSelectionStore.setContentRevision("revision-1")
        runCurrent()

        assertEquals("learning a revision must not bump content generation", generation, MovieSelectionStore.contentGeneration.value)
        assertEquals("learning a revision must not replace the media item", mediaId, player.currentMediaItem?.mediaId)
        assertEquals("learning a revision must not restart frames", frameGeneration, PlaybackController.frameGeneration.value)
        assertTrue("no save under null revision on refinement", saves.none { it.first == null })

        MovieSelectionStore.clear()
        runCurrent()
        assertEquals(Triple("revision-1", sha, 120_000L), saves.last())
        assertEquals(120_000L, SettingsStore.resumePosition(uri.toString(), "revision-1", sha))
    }

    @Test
    fun `switching and clearing before duration is known preserves both resume slots`() = runTest {
        PlaybackController.get(context)
        val first = Uri.parse("content://test/unknown-duration-first")
        val second = Uri.parse("content://test/unknown-duration-second")
        SettingsStore.setResumePosition(first.toString(), 30_000L, "first")
        SettingsStore.setResumePosition(second.toString(), 40_000L, "second")
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { uri, rev -> SettingsStore.resumePosition(uri, rev) },
            saveResumePosition = { uri, rev, pos -> SettingsStore.setResumePosition(uri, pos, rev) },
            playbackDuration = { 0L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(first, "First", null, "first")
        runCurrent()
        MovieSelectionStore.select(second, "Second", null, "second")
        runCurrent()
        MovieSelectionStore.clear()
        runCurrent()

        assertEquals(30_000L, SettingsStore.resumePosition(first.toString(), "first"))
        assertEquals(40_000L, SettingsStore.resumePosition(second.toString(), "second"))
    }

    @Test
    fun `clearing a selection does not save position from a different player item`() = runTest {
        val player = PlaybackController.get(context)
        val uri = Uri.parse("content://test/bound-resume")
        SettingsStore.setResumePosition(uri.toString(), 30_000L, "original")
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { key, rev -> SettingsStore.resumePosition(key, rev) },
            saveResumePosition = { key, rev, pos -> SettingsStore.setResumePosition(key, pos, rev) },
            playbackPosition = { 10_000L },
            playbackDuration = { 60_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Original", null, "original")
        runCurrent()
        player.setMediaItem(MediaItem.fromUri("content://test/other-item"))
        MovieSelectionStore.clear()
        runCurrent()

        assertEquals(30_000L, SettingsStore.resumePosition(uri.toString(), "original"))
    }
}
