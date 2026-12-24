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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for coordinator binding transitions and playback resume persistence. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaPreparationPlaybackBranchCoverageTest {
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
    fun `partial identity callbacks use identity read and legacy save`() = runTest {
        val uri = Uri.parse("content://test/partial-read")
        val sha = "a".repeat(64)
        var readUri: String? = null
        var readRevision: String? = null
        var readSha: String? = null
        var readMigrate: Boolean? = null
        val legacySaves = mutableListOf<Pair<String?, Long>>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 12_000L },
            saveResumePosition = { _, rev, pos -> legacySaves += rev to pos },
            resumePositionFor = { u, rev, s, migrate ->
                readUri = u
                readRevision = rev
                readSha = s
                readMigrate = migrate
                34_000L
            },
            saveResumePositionFor = null,
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), "rev-1")
        runCurrent()

        assertEquals(uri.toString(), readUri)
        assertEquals("rev-1", readRevision)
        assertEquals(sha, readSha)
        assertEquals(true, readMigrate)
        assertEquals(34_000L, PlaybackController.lastSubmittedStartPositionMs)

        MovieSelectionStore.clear()
        runCurrent()

        assertEquals(listOf("rev-1" to 120_000L), legacySaves)
    }

    @Test
    fun `partial identity callbacks use legacy read and identity save`() = runTest {
        val uri = Uri.parse("content://test/partial-save")
        val sha = "b".repeat(64)
        var legacyReadUri: String? = null
        var legacyReadRevision: String? = null
        val identitySaves = mutableListOf<Triple<String?, String?, Long>>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { u, rev ->
                legacyReadUri = u
                legacyReadRevision = rev
                5_000L
            },
            saveResumePosition = { _, _, _ -> error("legacy save must not be used") },
            resumePositionFor = null,
            saveResumePositionFor = { _, rev, s, pos -> identitySaves += Triple(rev, s, pos) },
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), "rev-1")
        runCurrent()
        assertEquals(uri.toString(), legacyReadUri)
        assertEquals("rev-1", legacyReadRevision)
        assertEquals(5_000L, PlaybackController.lastSubmittedStartPositionMs)

        MovieSelectionStore.clear()
        runCurrent()
        assertEquals(listOf(Triple("rev-1", sha, 120_000L)), identitySaves)
    }

    @Test
    fun `same identity slot generation change starts fresh and persists zero`() = runTest {
        val uri = Uri.parse("content://test/identity-slot")
        val sha = "c".repeat(64)
        val saves = mutableListOf<Triple<String?, String?, Long>>()
        var resumeReads = 0
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = { _, _, _, _ ->
                resumeReads += 1
                30_000L
            },
            saveResumePositionFor = { _, rev, s, pos -> saves += Triple(rev, s, pos) },
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        val player = PlaybackController.peek()
        val info = MediaInfo(name = "Movie", sizeBytes = 100L, durationMs = 5_000L, sha256 = sha)
        MovieSelectionStore.select(uri, "Movie", info, "rev-1")
        runCurrent()
        val firstMediaId = player?.currentMediaItem?.mediaId
        assertEquals(30_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(1, resumeReads)

        MovieSelectionStore.setInfo(info.copy(durationMs = 7_000L))
        runCurrent()

        assertNotEquals(firstMediaId, player?.currentMediaItem?.mediaId)
        assertEquals(0L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(1, resumeReads)
        assertEquals(listOf(Triple("rev-1", sha, 0L)), saves)
    }

    @Test
    fun `already submitted item binds and marks played without resubmission`() = runTest {
        val uri = Uri.parse("content://test/already-submitted")
        val player = checkNotNull(PlaybackController.peek())
        MovieSelectionStore.select(uri, "Movie", MediaInfo(name = "Movie"), "rev-1")
        val generation = MovieSelectionStore.contentGeneration.value
        assertTrue(
            PlaybackController.submit(
                player = player,
                uri = uri.toString(),
                contentGeneration = generation,
                title = "Movie",
                contentRevision = "rev-1",
            ),
        )
        val mediaId = player.currentMediaItem?.mediaId
        val frameGeneration = PlaybackController.frameGeneration.value
        val played = mutableListOf<Uri>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = { played += it },
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
        ).start()
        runCurrent()

        assertEquals(listOf(uri), played)
        assertEquals(mediaId, player.currentMediaItem?.mediaId)
        assertEquals(frameGeneration, PlaybackController.frameGeneration.value)

        val updatedInfo = MediaInfo(name = "Renamed")
        MovieSelectionStore.update("Renamed", updatedInfo, "rev-1")
        runCurrent()

        assertEquals("metadata refinement must reuse the established binding", listOf(uri), played)
        assertEquals(mediaId, player.currentMediaItem?.mediaId)
        assertEquals(frameGeneration, PlaybackController.frameGeneration.value)
    }

    @Test
    fun `legacy callbacks resume same sha after revision change without starting fresh`() = runTest {
        val uri = Uri.parse("content://test/legacy-revision")
        val sha = "d".repeat(64)
        val saves = mutableListOf<Pair<String?, Long>>()
        var legacyReads = 0
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ ->
                legacyReads += 1
                25_000L
            },
            saveResumePosition = { _, rev, pos -> saves += rev to pos },
            playbackPosition = { 10_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), "rev-1")
        runCurrent()
        val firstMediaId = PlaybackController.peek()?.currentMediaItem?.mediaId
        assertEquals(25_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(1, legacyReads)

        MovieSelectionStore.setContentRevision("rev-2")
        runCurrent()

        assertEquals("same sha replacement may resume through the shared slot", 25_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertNotEquals(firstMediaId, PlaybackController.peek()?.currentMediaItem?.mediaId)
        assertEquals(listOf("rev-1" to 10_000L), saves)
        assertEquals(2, legacyReads)
    }

    @Test
    fun `connected refinement skips legacy migration but still saves bound position`() = runTest {
        val uri = Uri.parse("content://test/connected-refine")
        val sha = "e".repeat(64)
        val migrations = mutableListOf<Boolean>()
        val saves = mutableListOf<Triple<String?, String?, Long>>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { true },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = { _, _, _, migrate ->
                migrations += migrate
                0L
            },
            saveResumePositionFor = { _, rev, s, pos -> saves += Triple(rev, s, pos) },
            playbackPosition = { 120_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha), contentRevision = null)
        runCurrent()
        assertEquals(emptyList<Boolean>(), migrations)

        MovieSelectionStore.setContentRevision("rev-1")
        runCurrent()
        assertTrue("connected refinement must not read a legacy slot", migrations.isEmpty())
        assertEquals(0, saves.size)

        MovieSelectionStore.clear()
        runCurrent()
        assertEquals(listOf(Triple("rev-1", sha, 120_000L)), saves)
    }

    @Test
    fun `stale legacy slot with real new resume position submits it without zeroing`() = runTest {
        val uri = Uri.parse("content://test/stale-real-position")
        val sha = "f".repeat(64)
        val migrations = mutableListOf<Boolean>()
        val saves = mutableListOf<Triple<String?, String?, Long>>()
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
            resumePositionFor = { _, _, _, migrate ->
                migrations += migrate
                42_000L
            },
            saveResumePositionFor = { _, rev, s, pos -> saves += Triple(rev, s, pos) },
            playbackPosition = { 10_000L },
            playbackDuration = { 600_000L },
        ).start()
        runCurrent()

        MovieSelectionStore.select(uri, "Movie", MediaInfo(), "rev-1")
        runCurrent()
        assertEquals(42_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(listOf(true), migrations)

        MovieSelectionStore.update("Movie", MediaInfo(sha256 = sha), "rev-2")
        runCurrent()

        assertEquals("new confirmed content keeps its own resume position", 42_000L, PlaybackController.lastSubmittedStartPositionMs)
        assertEquals(listOf(true, false), migrations)
        assertTrue("stale legacy cleanup must not overwrite the live new slot", saves.isEmpty())
    }

    @Test
    fun `replacing the active player clears binding and resubmits selection`() = runTest {
        val uri = Uri.parse("content://test/player-replacement")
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
        val oldMediaId = PlaybackController.peek()?.currentMediaItem?.mediaId
        assertEquals(listOf(uri), played)

        PlaybackController.release()
        runCurrent()
        assertNull(PlaybackController.peek())

        PlaybackController.get(context)
        runCurrent()

        assertEquals(listOf(uri, uri), played)
        assertNotEquals(oldMediaId, PlaybackController.peek()?.currentMediaItem?.mediaId)
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), MovieSelectionStore.contentGeneration.value),
            PlaybackController.submittedContent.value,
        )
    }

    @Test
    fun `submit resubmits same uri generation when the player media item changed`() {
        val player = PlaybackController.get(context)

        assertTrue(PlaybackController.submit(player, "content://test/a", 1L))
        val firstMediaId = player.currentMediaItem?.mediaId
        val firstFrame = PlaybackController.frameGeneration.value
        player.setMediaItem(MediaItem.fromUri("content://test/other"))

        assertTrue(PlaybackController.submit(player, "content://test/a", 1L))

        assertNotEquals(firstMediaId, player.currentMediaItem?.mediaId)
        assertTrue(PlaybackController.frameGeneration.value > firstFrame)
        assertEquals(
            PlaybackController.PreparedContent("content://test/a", 1L),
            PlaybackController.submittedContent.value,
        )
    }

    @Test
    fun `retry and prepared checks reject a released player and release saves selected null hash`() {
        val old = PlaybackController.get(context)
        PlaybackController.release()
        val current = PlaybackController.get(context)

        assertFalse(PlaybackController.retry(old))
        assertFalse(PlaybackController.isPreparedFor(old, "content://test/a", 0L))
        assertFalse(PlaybackController.retry(current))

        val uri = Uri.parse("content://document/selected-only-null-sha")
        MovieSelectionStore.select(uri, "Selected", MediaInfo(sha256 = null), "rev-x")
        current.setMediaItem(MediaItem.fromUri(uri))
        SettingsStore.setResumePosition(uri.toString(), 7_000L, "rev-x", null)

        PlaybackController.release()

        assertEquals(0L, SettingsStore.resumePosition(uri.toString(), "rev-x", null))
    }

    @Test
    fun `release keeps confirmed submitted hash when selected info loses its hash`() {
        val player = PlaybackController.get(context)
        val uri = Uri.parse("content://document/confirmed-hash")
        val sha = "1".repeat(64)
        MovieSelectionStore.select(uri, "Movie", MediaInfo(sha256 = sha, sizeBytes = 10L), "rev-1")
        val generation = MovieSelectionStore.contentGeneration.value
        assertTrue(
            PlaybackController.submit(
                player = player,
                uri = uri.toString(),
                contentGeneration = generation,
                contentRevision = "rev-1",
                sha256 = "  ${sha.uppercase()}  ",
            ),
        )
        MovieSelectionStore.update("Movie", MediaInfo(sha256 = null, sizeBytes = 10L), "rev-1")
        SettingsStore.setResumePosition(uri.toString(), 45_000L, "rev-1", sha)

        PlaybackController.release()

        assertEquals(0L, SettingsStore.resumePosition(uri.toString(), "rev-1", sha))
    }
}
