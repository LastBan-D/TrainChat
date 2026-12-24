package dev.trainchat.media

import android.content.Context
import android.net.Uri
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

/** Branch coverage for resume slots, identity-aware replacement and binding cleanup. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaPreparationCoordinatorCoverageTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SettingsStore.init(context)
        MovieSelectionStore.clear()
        PlaybackController.release()
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        PlaybackController.get(context)
    }

    @After
    fun tearDown() {
        PlaybackController.release()
        MovieSelectionStore.clear()
    }

    @Test
    fun `clearing selection saves the bound position under confirmed revision and hash`() = runTest {
        val uri = Uri.parse("content://test/clear-save")
        val sha = "a".repeat(64)
        val saves = mutableListOf<Triple<String?, String?, Long>>()
        PlaybackController.get(context)
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = { _, _, _, _ -> 0L },
            saveResumePositionFor = { u, rev, s, pos -> saves += Triple(rev, s, pos) },
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), "rev-1")
        runCurrent()
        MovieSelectionStore.setInfo(MediaInfo(sha256 = sha))
        runCurrent()
        MovieSelectionStore.clear()
        runCurrent()

        assertEquals(listOf(Triple("rev-1", sha, 120_000L)), saves)
    }

    @Test
    fun `position near the end is saved as zero instead of an almost finished offset`() = runTest {
        val uri = Uri.parse("content://test/near-end")
        val saves = mutableListOf<Long>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, pos -> saves += pos },
            playbackPosition = { 598_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()
        MovieSelectionStore.select(uri, "Movie", MediaInfo(), "rev-1")
        runCurrent()
        MovieSelectionStore.clear()
        runCurrent()

        assertEquals(listOf(0L), saves)
    }

    @Test
    fun `connected sessions always start replacement content at zero`() = runTest {
        val uri = Uri.parse("content://test/connected-restart")
        val sha = "b".repeat(64)
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { true },
            markPlayed = {},
            resumePosition = { _, _ -> 42_000L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = { _, _, _, _ -> 42_000L },
            saveResumePositionFor = { _, _, _, _ -> },
            playbackPosition = { 10_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), "rev-1")
        runCurrent()
        assertEquals(0L, PlaybackController.lastSubmittedStartPositionMs)

        MovieSelectionStore.setContentRevision("rev-2")
        runCurrent()
        assertEquals("connected sessions must not resume replaced content", 0L, PlaybackController.lastSubmittedStartPositionMs)
    }

    @Test
    fun `learning a hash after selection refines binding without legacy migration`() = runTest {
        val uri = Uri.parse("content://test/hash-learned")
        val migrated = mutableListOf<Boolean>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = { _, _, _, allow ->
                migrated += allow
                0L
            },
            saveResumePositionFor = { _, _, _, _ -> },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(), "rev-1")
        runCurrent()
        migrated.clear()
        val mediaId = PlaybackController.peek()?.currentMediaItem?.mediaId
        MovieSelectionStore.setInfo(MediaInfo(sha256 = "c".repeat(64)))
        runCurrent()

        assertEquals("hash refinement must not resubmit", mediaId, PlaybackController.peek()?.currentMediaItem?.mediaId)
        assertTrue("hash-only refinement must not migrate legacy slots", migrated.isEmpty())
    }

    @Test
    fun `legacy callbacks without identity slots start replaced content fresh`() = runTest {
        val uri = Uri.parse("content://test/legacy-collision")
        val saves = mutableListOf<Long>()
        val resumes = mutableListOf<Long>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ ->
                resumes += 30_000L
                30_000L
            },
            saveResumePosition = { _, _, pos -> saves += pos },
            playbackPosition = { 30_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()
        val mediaId = PlaybackController.peek()?.currentMediaItem?.mediaId

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = "d".repeat(64)), "rev-1")
        runCurrent()
        saves.clear()
        resumes.clear()
        val firstGeneration = MovieSelectionStore.contentGeneration.value
        MovieSelectionStore.setInfo(MediaInfo(sha256 = "e".repeat(64)))
        runCurrent()

        assertNotEquals(firstGeneration, MovieSelectionStore.contentGeneration.value)
        assertNotEquals("replacement must submit a new media item", mediaId, PlaybackController.peek()?.currentMediaItem?.mediaId)
        assertEquals("ambiguous legacy slot must be zeroed", 0L, saves.last())
        assertEquals(0L, PlaybackController.lastSubmittedStartPositionMs)
        assertTrue("ambiguous slot must not be inherited", resumes.none { it == 30_000L })
    }

    @Test
    fun `clean stale legacy slot for new confirmed hash writes zero when no own position exists`() = runTest {
        val uri = Uri.parse("content://test/stale-legacy")
        val saves = mutableListOf<Pair<String?, Long>>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, pos -> saves += Pair(null, pos) },
            resumePositionFor = { _, _, _, _ -> 0L },
            saveResumePositionFor = { _, _, sha, pos -> saves += Pair(sha, pos) },
            playbackPosition = { 0L },
            playbackDuration = { 0L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(), "rev-1")
        runCurrent()
        saves.clear()
        MovieSelectionStore.setInfo(MediaInfo(sha256 = "f".repeat(64)))
        MovieSelectionStore.setContentRevision("rev-2")
        runCurrent()

        assertTrue("new sha slot must be initialized to zero", saves.contains(Pair("f".repeat(64), 0L)))
    }

    @Test
    fun `null player defers binding until a player exists and null uri clears the binding`() = runTest {
        PlaybackController.release()
        val uri = Uri.parse("content://test/null-player")
        val played = mutableListOf<Uri>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = { played += it },
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
        ).start()
        runCurrent()
        MovieSelectionStore.select(uri, "Movie", MediaInfo(), "rev-1")
        runCurrent()
        assertTrue("a selection without a player is not bound or played", played.isEmpty())

        PlaybackController.get(context)
        runCurrent()
        assertEquals(listOf(uri), played)

        MovieSelectionStore.clear()
        runCurrent()
        MovieSelectionStore.select(uri, "Movie 2", MediaInfo(), "rev-1")
        runCurrent()
        assertEquals(2, played.size)
    }
}
