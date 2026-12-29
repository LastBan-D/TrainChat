package dev.trainchat.di

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MovieSelectionCoordinatorTest {
    @get:Rule val folder = TemporaryFolder()
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SettingsStore.init(context)
        SettingsStore.movieUri = null
        SettingsStore.movieName = null
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)
        MovieSelectionStore.clear()
    }

    @After
    fun tearDown() {
        MovieSelectionStore.clear()
        SettingsStore.movieUri = null
        SettingsStore.movieName = null
        mediaLibraryStore.resetForTests()
    }

    @Test
    fun `cancelled scope cannot start picker or retain a probe token`() = runTest {
        val tokens = MovieProbeTokens()
        val cancelled = kotlinx.coroutines.Job().apply { cancel() }
        val coordinator = MovieSelectionCoordinator(context, kotlinx.coroutines.CoroutineScope(cancelled), tokens, ShaProbeGuard())
        val uri = folder.newFile("cancelled.mp4").toUri()
        coordinator.selectPickedMovie(uri)
        assertFalse(tokens.isActive(uri.toString()))
        assertFalse(MovieSelectionStore.probing.value)
        assertNull(MovieSelectionStore.uri.value)
    }

    @Test
    fun `scan rename preserves hash and selection generation`() = runTest {
        val uri = folder.newFile("old.mp4").toUri()
        val info = MediaInfo(name = "Old", sha256 = "verified")
        MovieSelectionStore.select(uri, "Old", info, "r1")
        SettingsStore.saveMovie(uri.toString(), "Old")
        val generation = MovieSelectionStore.contentGeneration.value
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard())
        coordinator.syncSelectedMovie(uri, "New", info, "r1")
        assertEquals("New", SettingsStore.movieName)
        assertEquals("New", MovieSelectionStore.name.value)
        assertEquals("verified", MovieSelectionStore.info.value?.sha256)
        assertEquals(generation, MovieSelectionStore.contentGeneration.value)
    }

    @Test
    fun `returning to A discards the first outstanding hash and reads A again`() = runTest {
        val a = folder.newFile("a.mp4").toUri()
        val b = folder.newFile("b.mp4").toUri()
        mediaLibraryStore.add(LibraryMovie(a.toString(), "A"))
        val old = CompletableDeferred<String>()
        val fresh = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            assertEquals(a, it)
            (if (++reads == 1) old else fresh).await()
        }

        MovieSelectionStore.select(a, "A")
        SettingsStore.movieUri = a.toString()
        coordinator.ensureMovieSha(a)
        runCurrent()
        MovieSelectionStore.select(b, "B")
        SettingsStore.movieUri = b.toString()
        MovieSelectionStore.select(a, "A again")
        SettingsStore.movieUri = a.toString()
        coordinator.ensureMovieSha(a)
        runCurrent()
        assertEquals(1, reads)
        old.complete("old-hash")
        runCurrent()
        assertEquals(2, reads)
        assertEquals("A again", MovieSelectionStore.name.value)
        assertNull(MovieSelectionStore.info.value?.sha256)
        assertNull(mediaLibraryStore.movies.value.single().sha256)
        assertFalse(MovieSelectionStore.probing.value)
        fresh.complete("new-hash")
        runCurrent()
        assertEquals("new-hash", MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `reselecting the same URI while hashing reuses the active read`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "A"))
        val hash = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            reads += 1
            hash.await()
        }
        MovieSelectionStore.select(uri, "A")
        SettingsStore.movieUri = uri.toString()
        coordinator.ensureMovieSha(uri)
        runCurrent()
        MovieSelectionStore.select(uri, "A again")
        coordinator.ensureMovieSha(uri)
        runCurrent()
        hash.complete("the-hash")
        runCurrent()
        assertEquals(1, reads)
        assertEquals("A again", MovieSelectionStore.name.value)
        assertEquals("the-hash", MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `replacement at the same URI invalidates the old read`() = runTest {
        val file = folder.newFile("a.mp4").apply { writeText("old") }
        val uri = file.toUri()
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "A", sizeBytes = file.length()))
        val firstHash = CompletableDeferred<String>()
        val cancelled = CompletableDeferred<Unit>()
        val newHash = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            if (++reads == 1) {
                try {
                    firstHash.await()
                } finally {
                    cancelled.complete(Unit)
                }
            } else {
                newHash.await()
            }
        }
        MovieSelectionStore.select(uri, "A")
        SettingsStore.movieName = "A"
        SettingsStore.movieUri = uri.toString()
        coordinator.ensureMovieSha(uri)
        runCurrent()

        file.writeText("a longer replacement")
        coordinator.selectPickedMovie(uri)
        cancelled.await()
        newHash.complete("replacement-hash")
        MovieSelectionStore.probing.first { !it }
        runCurrent()
        assertEquals(2, reads)
        assertEquals("replacement-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("replacement-hash", mediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `content generation changes for replacement bytes but not metadata-only rename`() = runTest {
        val uri = folder.newFile("movie.mp4").toUri()
        MovieSelectionStore.clear()
        MovieSelectionStore.select(
            uri,
            "Movie",
            MediaInfo(name = "Movie", sizeBytes = 10, durationMs = 1000, sha256 = "a".repeat(64)),
            "rev-1",
        )
        val initial = MovieSelectionStore.contentGeneration.value
        MovieSelectionStore.update("Renamed movie", null)
        assertEquals(initial, MovieSelectionStore.contentGeneration.value)
        MovieSelectionStore.setContentRevision("rev-2")
        val revisionChanged = MovieSelectionStore.contentGeneration.value
        assertTrue(revisionChanged > initial)
        MovieSelectionStore.setInfo(MediaInfo(name = "Renamed movie", sizeBytes = 10, durationMs = 1000, sha256 = "b".repeat(64)))
        val hashChanged = MovieSelectionStore.contentGeneration.value
        assertTrue(hashChanged > revisionChanged)
        // Revalidation through a null hash is not itself a content change.
        MovieSelectionStore.setInfo(MediaInfo(name = "Renamed movie", sizeBytes = 10, durationMs = 1000, sha256 = null))
        assertEquals(hashChanged, MovieSelectionStore.contentGeneration.value)
        MovieSelectionStore.setInfo(MediaInfo(name = "Renamed movie", sizeBytes = 10, durationMs = 1000, sha256 = "b".repeat(64)))
        assertEquals(hashChanged, MovieSelectionStore.contentGeneration.value)
        MovieSelectionStore.setInfo(MediaInfo(name = "Renamed movie", sizeBytes = 11, durationMs = 1000, sha256 = "b".repeat(64)))
        assertTrue(MovieSelectionStore.contentGeneration.value > hashChanged)
        val beforeClear = MovieSelectionStore.contentGeneration.value
        MovieSelectionStore.clear()
        assertTrue(MovieSelectionStore.contentGeneration.value > beforeClear)
        MovieSelectionStore.clear()
    }

    @Test
    fun `startup revalidates a saved hash when the current revision cannot be verified`() = runTest {
        val file = folder.newFile("a.mp4").apply { writeText("cached") }
        val uri = file.toUri()
        mediaLibraryStore.add(
            LibraryMovie(
                uri.toString(),
                "Cached",
                sizeBytes = file.length(),
                sha256 = "cached-hash",
                contentRevision = "d:1|g:1",
            ),
        )
        SettingsStore.movieUri = uri.toString()
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            "fresh-startup-hash"
        }
        coordinator.restoreLastMovie()
        val info = MovieSelectionStore.info.first { it?.sha256 != null }
        assertEquals(uri, MovieSelectionStore.uri.value)
        assertEquals("Cached", MovieSelectionStore.name.value)
        assertEquals("fresh-startup-hash", info?.sha256)
        assertFalse(MovieSelectionStore.probing.value)
    }

    @Test
    fun `unknown revision revalidates bytes instead of trusting cached hash`() = runTest {
        val file = folder.newFile("a.mp4").apply { writeText("new content") }
        val uri = file.toUri()
        mediaLibraryStore.add(
            LibraryMovie(
                uri.toString(),
                "Cached",
                sizeBytes = file.length(),
                sha256 = "stale-hash",
                contentRevision = null,
            ),
        )
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            reads++
            "fresh-hash"
        }
        val info = MediaInfo(name = "Cached", sizeBytes = file.length(), sha256 = "stale-hash")
        coordinator.selectLibraryMovie(uri, "Cached", info, null)
        runCurrent()
        assertEquals(1, reads)
        assertEquals("fresh-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("fresh-hash", mediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `restore revalidates bytes when equal-length replacement preserves provider metadata`() = runTest {
        val file = folder.newFile("same.mp4").apply { writeBytes(ByteArray(16) { 1 }) }
        val uri = file.toUri()
        val revision = "d:100|g:1|s:16"
        mediaLibraryStore.add(
            LibraryMovie(
                uri.toString(),
                "Same",
                sizeBytes = 16,
                sha256 = "old-hash",
                contentRevision = revision,
                addedAt = 1,
            ),
        )
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Same"
        // Simulate a process restart after replacing bytes at the same URI while the
        // provider still reports the same size and revision metadata.
        file.writeBytes(ByteArray(16) { 2 })
        val seen = mutableListOf<String?>()
        val collector = launch { MovieSelectionStore.info.collect { seen += it?.sha256 } }
        val coordinator = MovieSelectionCoordinator(
            context,
            this,
            MovieProbeTokens(),
            ShaProbeGuard(),
            readSha = { "new-hash" },
            inspectFile = { MovieFileState(size = 16, modifiedAt = 100, revision = revision) },
        )

        coordinator.restoreLastMovie()
        val info = MovieSelectionStore.info.first { it?.sha256 == "new-hash" }
        runCurrent()

        assertEquals("new-hash", info?.sha256)
        assertTrue("cached hash must not be published before revalidation", seen.none { it == "old-hash" })
        assertEquals("new-hash", mediaLibraryStore.movies.value.single().sha256)
        collector.cancel()
    }

    @Test
    fun `picker selection revalidates a saved hash with unchanged provider metadata`() = runTest {
        val file = folder.newFile("picked.mp4").apply { writeBytes(ByteArray(16) { 1 }) }
        val uri = file.toUri()
        val revision = "d:200|g:1|s:16"
        mediaLibraryStore.add(
            LibraryMovie(
                uri.toString(),
                "Picked",
                sizeBytes = 16,
                sha256 = "old-hash",
                contentRevision = revision,
                addedAt = 1,
            ),
        )
        var reads = 0
        val coordinator = MovieSelectionCoordinator(
            context,
            this,
            MovieProbeTokens(),
            ShaProbeGuard(),
            readSha = {
                reads += 1
                "fresh-picked-hash"
            },
            inspectFile = { MovieFileState(size = 16, modifiedAt = 200, revision = revision) },
        )

        coordinator.selectPickedMovie(uri)
        val info = MovieSelectionStore.info.first { it?.sha256 == "fresh-picked-hash" }
        runCurrent()

        assertEquals(1, reads)
        assertEquals("fresh-picked-hash", info?.sha256)
        assertEquals("fresh-picked-hash", mediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `failed video read is distinct and can be retried`() = runTest {
        val file = folder.newFile("retry.mp4").apply { writeBytes(ByteArray(16) { 3 }) }
        val uri = file.toUri()
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "Retry", sizeBytes = file.length()))
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            if (++reads == 1) null else "verified-after-retry"
        }

        MovieSelectionStore.select(uri, "Retry")
        SettingsStore.movieUri = uri.toString()
        coordinator.ensureMovieSha(uri)
        runCurrent()
        assertTrue(MovieSelectionStore.verificationFailed.value)
        assertEquals(uri, MovieSelectionStore.uri.value)

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        assertFalse(MovieSelectionStore.verificationFailed.value)
        assertEquals("verified-after-retry", MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `scan revision change invalidates selected hash and stale probe cannot restore it`() = runTest {
        val file = folder.newFile("a.mp4").apply { writeText("old") }
        val uri = file.toUri()
        mediaLibraryStore.add(
            LibraryMovie(
                uri.toString(),
                "A",
                sizeBytes = file.length(),
                sha256 = "old-hash",
                contentRevision = "rev-1",
            ),
        )
        val old = CompletableDeferred<String>()
        val fresh = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            (if (++reads == 1) old else fresh).await()
        }
        val staleInfo = MediaInfo(name = "A", sizeBytes = file.length(), sha256 = "old-hash")
        coordinator.selectLibraryMovie(uri, "A", staleInfo, "rev-1")
        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        // A rescan publishes a new revision and clears the retired fingerprint.
        mediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri.toString(),
                    "A",
                    sizeBytes = file.length(),
                    addedAt = 1,
                    contentRevision = "rev-2",
                ),
            ),
        )
        coordinator.syncSelectedMovie(uri, "A", MediaInfo(name = "A", sizeBytes = file.length()), "rev-2")
        runCurrent()
        assertEquals("rev-2", MovieSelectionStore.contentRevision.value)
        assertNull(mediaLibraryStore.movies.value.single().sha256)
        old.complete("old-hash")
        runCurrent()
        assertNull(MovieSelectionStore.info.value?.sha256)
        assertEquals(2, reads)
        fresh.complete("new-hash")
        runCurrent()
        assertEquals("new-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("rev-2", mediaLibraryStore.movies.value.single().contentRevision)
    }
}
