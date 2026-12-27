package dev.trainchat.di

import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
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
import org.robolectric.shadows.ShadowContentResolver

/** Extra branch coverage for movie selection, revision and metadata reconciliation. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MovieSelectionCoordinatorBranchCoverageTest {
    @get:Rule val folder = TemporaryFolder()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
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

    private fun TestScope.coordinator(
        inspectFile: (suspend (Uri) -> MovieFileState?)? = { MovieFileState(16, 100, "rev-1") },
        readSha: suspend (Uri) -> String? = { "fresh-hash" },
        tokens: MovieProbeTokens = MovieProbeTokens(),
        guard: ShaProbeGuard = ShaProbeGuard(),
    ) = MovieSelectionCoordinator(
        appContext = ApplicationProvider.getApplicationContext(),
        scope = this,
        pickerProbeTokens = tokens,
        shaProbes = guard,
        inspectFile = inspectFile,
        readSha = readSha,
    )

    /** Waits for all coordinator coroutines (including IO-backed probes) launched by [action]. */
    private suspend fun TestScope.awaitLaunches(action: () -> Unit) {
        val root = checkNotNull(coroutineContext[Job]) { "TestScope has no Job" }
        val before = root.children.toSet()
        val handled = mutableSetOf<Job>()
        action()
        while (true) {
            runCurrent()
            val next = root.children.firstOrNull { it !in before && it !in handled && !it.isCompleted }
            if (next == null) break
            handled += next
            next.join()
        }
        runCurrent()
    }

    private fun tempMovie(name: String): Uri {
        val file = folder.newFile(name).apply { writeText("data") }
        return file.toUri()
    }

    @Test
    fun `ensureMovieSha drops stale generation and retries after guard invalidation`() = runTest {
        val uri = tempMovie("gen.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-1"))
        MovieSelectionStore.select(uri, "A", contentRevision = "rev-1")
        SettingsStore.movieUri = key

        val first = CompletableDeferred<String>()
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            first.await()
        })
        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        MovieSelectionStore.clear()
        first.complete("stale-hash")
        runCurrent()

        assertEquals(1, reads)
        assertNull(mediaLibraryStore.movies.value.single().sha256)
        assertNull(MovieSelectionStore.info.value?.sha256)

        MovieSelectionStore.select(uri, "A", contentRevision = "rev-1")
        SettingsStore.movieUri = key
        val guard = ShaProbeGuard()
        val second = CompletableDeferred<String>()
        var secondReads = 0
        val retried = coordinator(guard = guard, readSha = {
            secondReads++
            if (secondReads == 1) second.await() else "fresh-hash"
        })
        retried.ensureMovieSha(uri, force = true)
        runCurrent()
        guard.invalidate(key)
        second.complete("discarded-hash")
        runCurrent()

        assertEquals(2, secondReads)
        assertEquals("fresh-hash", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("fresh-hash", MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `ensureMovieSha ignores active picker probe and vanished library entry`() = runTest {
        val uri = tempMovie("skip.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-1"))
        MovieSelectionStore.select(uri, "A", contentRevision = "rev-1")
        SettingsStore.movieUri = key
        val tokens = MovieProbeTokens()
        val gate = CompletableDeferred<String>()
        var reads = 0
        val coordinator = coordinator(tokens = tokens, readSha = {
            reads++
            gate.await()
        })

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        val token = tokens.next(key)
        gate.complete("picker-stale")
        runCurrent()

        assertEquals(1, reads)
        assertNull(mediaLibraryStore.movies.value.single().sha256)
        assertNull(MovieSelectionStore.info.value?.sha256)
        tokens.finish(key, token)

        val goneGate = CompletableDeferred<String>()
        val vanished = coordinator(readSha = {
            reads++
            goneGate.await()
        })
        vanished.ensureMovieSha(uri, force = true)
        runCurrent()
        mediaLibraryStore.remove(uri)
        goneGate.complete("gone-hash")
        runCurrent()

        assertEquals(2, reads)
        assertNull(mediaLibraryStore.movies.value.firstOrNull())
        assertNull(MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `ensureMovieSha drops read when library metadata changes during probe`() = runTest {
        val uri = tempMovie("changed.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-1"))
        MovieSelectionStore.select(uri, "A", contentRevision = "rev-1")
        SettingsStore.movieUri = key
        val gate = CompletableDeferred<String>()
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            if (reads == 1) gate.await() else "fresh-hash"
        })

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        mediaLibraryStore.addAll(listOf(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-2")))
        gate.complete("stale-hash")
        runCurrent()

        assertEquals("stale read must be retried once", 2, reads)
        assertEquals("fresh-hash", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("fresh-hash", MovieSelectionStore.info.value?.sha256)

        MovieSelectionStore.clear()
        MovieSelectionStore.select(uri, "A", contentRevision = "rev-2")
        SettingsStore.movieUri = key
        val cachedGate = CompletableDeferred<String>()
        val cached = coordinator(readSha = { cachedGate.await() })
        cached.ensureMovieSha(uri, force = true)
        runCurrent()
        mediaLibraryStore.addAll(
            listOf(LibraryMovie(key, "A", addedAt = 2, contentRevision = "rev-1", sha256 = "cached")),
        )
        cachedGate.complete("late-hash")
        runCurrent()

        assertEquals("cached", mediaLibraryStore.movies.value.single().sha256)
        assertNull(MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `ensureMovieSha fills missing selection info with hash-only metadata`() = runTest {
        val uri = tempMovie("hashonly.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-1"))
        MovieSelectionStore.select(uri, "A", contentRevision = "rev-1")
        SettingsStore.movieUri = key
        val coordinator = coordinator(readSha = { "only-hash" })

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()

        assertEquals(MediaInfo(sha256 = "only-hash"), MovieSelectionStore.info.value)
        assertEquals("only-hash", mediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `selectLibraryMovie clears previous name for unknown uri`() = runTest {
        val uri = Uri.parse("content://com.example.documents/document/new")
        SettingsStore.movieUri = "content://old/movie"
        SettingsStore.movieName = "Keep"
        val coordinator = coordinator(readSha = { "new-hash" })

        awaitLaunches {
            coordinator.selectLibraryMovie(uri, null, MediaInfo(name = "Meta", sha256 = "old"), "rev-1")
        }

        assertNull(SettingsStore.movieName)
        assertNull(MovieSelectionStore.name.value)
        assertEquals("new-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("Meta", MovieSelectionStore.info.value?.name)
        assertEquals("rev-1", MovieSelectionStore.contentRevision.value)
        assertEquals(uri, MovieSelectionStore.uri.value)
        val movie = mediaLibraryStore.movies.value.single()
        assertEquals("new", movie.name)
        assertEquals("new-hash", movie.sha256)
    }

    @Test
    fun `syncSelectedMovie covers info updates null revision and unchanged hashes`() = runTest {
        val uri = tempMovie("sync.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-1"))
        SettingsStore.movieUri = key
        SettingsStore.movieName = "Prev"
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            "sync-$reads"
        })

        MovieSelectionStore.select(uri, "A", info = null, contentRevision = "rev-1")
        coordinator.syncSelectedMovie(uri, null, MediaInfo(name = "Incoming", sha256 = "h1"), "rev-1")
        runCurrent()

        assertEquals(MediaInfo(name = "Incoming", sha256 = "h1"), MovieSelectionStore.info.value)
        assertEquals("Prev", SettingsStore.movieName)
        assertEquals(0, reads)

        awaitLaunches {
            coordinator.syncSelectedMovie(uri, null, MediaInfo(name = "X"), null)
        }
        assertNull(MovieSelectionStore.contentRevision.value)
        assertEquals(MediaInfo(name = "X", sha256 = "sync-1"), MovieSelectionStore.info.value)
        assertEquals("Prev", SettingsStore.movieName)
        assertEquals(1, reads)

        awaitLaunches {
            coordinator.syncSelectedMovie(uri, "Named", null, null)
        }
        assertEquals("sync-2", MovieSelectionStore.info.value?.sha256)
        assertEquals("X", MovieSelectionStore.info.value?.name)
        assertEquals(2, reads)

        MovieSelectionStore.clear()
        MovieSelectionStore.select(uri, "A", info = null, contentRevision = "rev-1")
        coordinator.syncSelectedMovie(uri, "A", null, "rev-1")
        runCurrent()
        assertNull(MovieSelectionStore.info.value)
        assertEquals(2, reads)
    }

    @Test
    fun `restoreLastMovie returns early without saved uri or when something is selected`() = runTest {
        val coordinator = coordinator(inspectFile = { error("inspect must not run without uri") })
        coordinator.restoreLastMovie()
        runCurrent()
        assertNull(MovieSelectionStore.uri.value)

        val saved = Uri.parse("content://com.example.documents/document/saved")
        val other = Uri.parse("content://com.example.documents/document/other")
        val inspected = mutableListOf<Uri>()
        val inspecting = coordinator(inspectFile = {
            inspected += it
            MovieFileState(16, 100, "rev-1")
        })
        SettingsStore.movieUri = saved.toString()
        MovieSelectionStore.select(other, "Other", info = MediaInfo(name = "Other", sha256 = "h"), contentRevision = "r")
        inspecting.restoreLastMovie()
        runCurrent()

        assertEquals(listOf(saved), inspected)
        assertEquals(other, MovieSelectionStore.uri.value)
        assertEquals("Other", MovieSelectionStore.name.value)
        assertEquals("h", MovieSelectionStore.info.value?.sha256)
        assertEquals(saved.toString(), SettingsStore.movieUri)
    }

    @Test
    fun `restoreLastMovie uses library name and drops cached hash on unknown revision`() = runTest {
        val uri = tempMovie("restore.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(
            LibraryMovie(
                uri = key,
                name = "LibName",
                sizeBytes = 4,
                addedAt = 200,
                sha256 = "old-hash",
                contentRevision = null,
            ),
        )
        SettingsStore.movieUri = key
        SettingsStore.movieName = null
        val seen = mutableListOf<String?>()
        val collector = launch { MovieSelectionStore.info.collect { seen += it?.sha256 } }
        runCurrent()
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = null) },
            readSha = { "fresh-hash" },
        )

        awaitLaunches { coordinator.restoreLastMovie() }

        assertEquals(uri, MovieSelectionStore.uri.value)
        assertEquals("LibName", MovieSelectionStore.name.value)
        assertEquals("fresh-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("LibName", MovieSelectionStore.info.value?.name)
        assertNull(MovieSelectionStore.contentRevision.value)
        assertEquals("fresh-hash", mediaLibraryStore.movies.value.single().sha256)
        assertTrue("old cached hash must not surface", seen.none { it == "old-hash" })
        collector.cancel()
    }

    @Test
    fun `restoreLastMovie merges cached metadata when revision matches then revalidates`() = runTest {
        val uri = tempMovie("merge.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(
            LibraryMovie(
                uri = key,
                name = "Cached",
                sizeBytes = 4,
                durationMs = 3_000,
                addedAt = 200,
                sha256 = "old-hash",
                contentRevision = "rev-1",
            ),
        )
        SettingsStore.movieUri = key
        SettingsStore.movieName = "Restored"
        val seen = mutableListOf<String?>()
        val collector = launch { MovieSelectionStore.info.collect { seen += it?.sha256 } }
        runCurrent()
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = "rev-1") },
            readSha = { "new-hash" },
        )

        awaitLaunches { coordinator.restoreLastMovie() }

        assertEquals("new-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("Restored", MovieSelectionStore.info.value?.name)
        assertEquals(3_000L, MovieSelectionStore.info.value?.durationMs)
        assertTrue("cached hash must not be published before revalidation", seen.none { it == "old-hash" })
        assertEquals("new-hash", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("rev-1", MovieSelectionStore.contentRevision.value)
        collector.cancel()
    }

    @Test
    fun `restoreLastMovie handles missing metadata name and ensures hash`() = runTest {
        val uri = Uri.parse("content://com.example.documents/document/missing-meta")
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = null
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 16, modifiedAt = 100, revision = "rev-x") },
            readSha = { "rescued-hash" },
        )

        awaitLaunches { coordinator.restoreLastMovie() }

        assertEquals(uri, MovieSelectionStore.uri.value)
        assertNull(MovieSelectionStore.name.value)
        assertEquals(MediaInfo(sha256 = "rescued-hash"), MovieSelectionStore.info.value)
        assertEquals("rev-x", MovieSelectionStore.contentRevision.value)
        assertEquals("rescued-hash", mediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `restoreLastMovie abandons probe when picker token is active`() = runTest {
        val uri = tempMovie("active.mp4")
        val key = uri.toString()
        SettingsStore.movieUri = key
        SettingsStore.movieName = "Title"
        val tokens = MovieProbeTokens()
        val token = tokens.next(key)
        var reads = 0
        val coordinator = coordinator(
            tokens = tokens,
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = "rev-1") },
            readSha = {
                reads++
                "hash"
            },
        )

        awaitLaunches { coordinator.restoreLastMovie() }

        assertEquals(uri, MovieSelectionStore.uri.value)
        assertEquals("Title", MovieSelectionStore.name.value)
        assertEquals("rev-1", MovieSelectionStore.contentRevision.value)
        assertNull(MovieSelectionStore.info.value)
        assertEquals(0, reads)
        assertTrue(mediaLibraryStore.movies.value.isEmpty())
        tokens.finish(key, token)
    }

    @Test
    fun `selectPickedMovie drops cached hash on unknown revision and publishes fresh sha`() = runTest {
        val uri = tempMovie("picked.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(
            LibraryMovie(
                uri = key,
                name = "Old",
                sizeBytes = 4,
                addedAt = 200,
                sha256 = "old-hash",
                contentRevision = "rev-1",
            ),
        )
        MovieSelectionStore.select(uri, "OldName", MediaInfo(name = "OldName", sha256 = "old-hash"), "rev-1")
        SettingsStore.movieUri = key
        SettingsStore.movieName = "OldName"
        var reads = 0
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = null) },
            readSha = {
                reads++
                "picked-fresh"
            },
        )

        awaitLaunches { coordinator.selectPickedMovie(uri) }

        assertEquals(1, reads)
        assertEquals("picked-fresh", MovieSelectionStore.info.value?.sha256)
        assertEquals("OldName", MovieSelectionStore.name.value)
        assertNull(MovieSelectionStore.contentRevision.value)
        assertEquals("picked-fresh", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("rev-1", mediaLibraryStore.movies.value.single().contentRevision)
        assertFalse(MovieSelectionStore.probing.value)
    }

    @Test
    fun `selectPickedMovie merges unchanged cache and revalidates bytes`() = runTest {
        val uri = tempMovie("cache.mp4")
        val key = uri.toString()
        mediaLibraryStore.add(
            LibraryMovie(
                uri = key,
                name = "Cached",
                sizeBytes = 4,
                durationMs = 3_000,
                addedAt = 200,
                sha256 = "cached-sha",
                contentRevision = "rev-1",
            ),
        )
        MovieSelectionStore.select(
            uri,
            "Old",
            MediaInfo(name = "Old", sizeBytes = 4, durationMs = 3_000, sha256 = "cached-sha"),
            "rev-1",
        )
        SettingsStore.movieUri = key
        SettingsStore.movieName = "Old"
        var reads = 0
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = "rev-1") },
            readSha = {
                reads++
                "new-hash"
            },
        )

        awaitLaunches { coordinator.selectPickedMovie(uri) }

        assertEquals(1, reads)
        assertEquals("Old", MovieSelectionStore.name.value)
        assertEquals(4L, MovieSelectionStore.info.value?.sizeBytes)
        assertEquals(3_000L, MovieSelectionStore.info.value?.durationMs)
        assertEquals("new-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("new-hash", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("rev-1", MovieSelectionStore.contentRevision.value)
        assertFalse(MovieSelectionStore.probing.value)
    }

    @Test
    fun `picker hash failure discards cached hash even when provider revision matches`() = runTest {
        val uri = tempMovie("unchanged-revision.mp4")
        val cached = MediaInfo(name = "Cached", sizeBytes = 4, sha256 = "stale-sha")
        mediaLibraryStore.add(
            LibraryMovie(
                uri = uri.toString(),
                name = "Cached",
                sizeBytes = 4,
                addedAt = 200,
                sha256 = "stale-sha",
                contentRevision = "rev-1",
            ),
        )
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = "rev-1") },
            readSha = { null },
        )

        coordinator.selectPickedMovie(uri)
        coordinator.syncSelectedMovie(uri, "Cached", cached, "rev-1")
        assertNull(MovieSelectionStore.info.value?.sha256)
        MovieSelectionStore.probing.first { !it }
        runCurrent()

        assertNull(MovieSelectionStore.info.value?.sha256)
        assertNull(mediaLibraryStore.movies.value.single().sha256)

        // A queued observation can arrive after the picker has finished.
        coordinator.syncSelectedMovie(uri, "Cached", cached, "rev-1")
        assertNull(MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `selectPickedMovie clears old name and handles null metadata on new uri`() = runTest {
        val previous = tempMovie("previous.mp4")
        val uri = Uri.parse("content://com.example.documents/document/newpick")
        val key = uri.toString()
        mediaLibraryStore.add(
            LibraryMovie(
                uri = key,
                name = "Prev",
                addedAt = 200,
                sha256 = "old-hash",
                contentRevision = "rev-1",
            ),
        )
        MovieSelectionStore.select(previous, "Prev", MediaInfo(name = "Prev", sha256 = "prev"), "prev-rev")
        SettingsStore.movieUri = previous.toString()
        SettingsStore.movieName = "Prev"
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 16, modifiedAt = 100, revision = null) },
            readSha = { null },
        )

        awaitLaunches { coordinator.selectPickedMovie(uri) }

        assertEquals(uri, MovieSelectionStore.uri.value)
        assertNull(MovieSelectionStore.name.value)
        assertEquals(MediaInfo(), MovieSelectionStore.info.value)
        assertNull(SettingsStore.movieName)
        assertEquals(key, SettingsStore.movieUri)
        assertFalse(MovieSelectionStore.probing.value)
        val movie = mediaLibraryStore.movies.value.first { it.uri == key }
        assertNull(movie.sha256)
        assertEquals("Prev", movie.name)
        assertEquals("rev-1", movie.contentRevision)
    }

    @Test
    fun `selectPickedMovie abandons probe when selection changes during inspection`() = runTest {
        val uri = Uri.parse("content://com.example.documents/document/late-inspect")
        val other = Uri.parse("content://com.example.documents/document/other")
        val gate = CompletableDeferred<MovieFileState?>()
        val started = CompletableDeferred<Unit>()
        val coordinator = coordinator(inspectFile = {
            started.complete(Unit)
            gate.await()
        })
        SettingsStore.movieName = "Late"

        coordinator.selectPickedMovie(uri)
        started.await()
        MovieSelectionStore.select(other, "Other", MediaInfo(name = "Other", sha256 = "other-hash"), "rev-other")
        SettingsStore.movieUri = other.toString()
        gate.complete(MovieFileState(16, 100, "rev-late"))
        runCurrent()

        assertEquals(other, MovieSelectionStore.uri.value)
        assertEquals("Other", MovieSelectionStore.name.value)
        assertEquals("other-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals(other.toString(), SettingsStore.movieUri)
        assertTrue(mediaLibraryStore.movies.value.none { it.uri == uri.toString() })
    }

    @Test
    fun `selectPickedMovie abandons publish when selection changes during hash read`() = runTest {
        val uri = tempMovie("late-hash.mp4")
        val key = uri.toString()
        val other = Uri.parse("content://com.example.documents/document/other")
        val hash = CompletableDeferred<String>()
        val started = CompletableDeferred<Unit>()
        val coordinator = coordinator(
            inspectFile = { MovieFileState(size = 4, modifiedAt = 100, revision = "rev-1") },
            readSha = {
                started.complete(Unit)
                hash.await()
            },
        )
        SettingsStore.movieName = "Old"

        coordinator.selectPickedMovie(uri)
        started.await()
        MovieSelectionStore.select(other, "Other", MediaInfo(name = "Other", sha256 = "other-hash"), "rev-other")
        SettingsStore.movieUri = other.toString()
        hash.complete("late-hash")
        runCurrent()

        assertEquals(other, MovieSelectionStore.uri.value)
        assertEquals("other-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals(other.toString(), SettingsStore.movieUri)
        val original = mediaLibraryStore.movies.value.firstOrNull { it.uri == key }
        assertTrue("metadata without hash may be published before the stale read", original != null)
        assertNull(original?.sha256)
    }

    @Test
    fun `releaseGrantUnlessSelected marks only the selected entry`() = runTest {
        val coordinator = coordinator()
        coordinator.releaseGrantUnlessSelected("content://absent/movie")
        assertFalse(MovieSelectionStore.accessLost.value)

        val present = "content://media/external/video/media/present"
        mediaLibraryStore.add(LibraryMovie(present, "Present", accessLost = false))
        coordinator.releaseGrantUnlessSelected(present)
        assertFalse(MovieSelectionStore.accessLost.value)

        val lost = "content://com.example.documents/document/lost"
        mediaLibraryStore.add(LibraryMovie(lost, "Lost", accessLost = true))
        MovieSelectionStore.select(Uri.parse(present), "Present")
        coordinator.releaseGrantUnlessSelected(lost)
        assertFalse(MovieSelectionStore.accessLost.value)
        MovieSelectionStore.select(Uri.parse(lost), "Lost")
        coordinator.releaseGrantUnlessSelected(lost)
        assertTrue(MovieSelectionStore.accessLost.value)
    }

    @Test
    fun `mergeCachedInfo fills missing metadata fields from previous entry`() {
        val previous = LibraryMovie(
            uri = "content://movie/a",
            name = "Previous",
            durationMs = 5_000,
            sizeBytes = 64,
            addedAt = 100,
            sha256 = "cached-sha",
        )
        val emptyFile = MovieFileState(size = null, modifiedAt = null, revision = null)

        assertEquals(
            MediaInfo(name = "Previous", sizeBytes = 64, durationMs = 5_000, sha256 = "cached-sha"),
            mergeCachedInfo(MediaInfo(), previous, emptyFile),
        )
        assertEquals(
            MediaInfo(name = "Incoming", sizeBytes = 64, durationMs = 7, sha256 = "cached-sha"),
            mergeCachedInfo(
                MediaInfo(name = "Incoming", sizeBytes = 64, durationMs = 7),
                previous,
                MovieFileState(size = 64, modifiedAt = 100, revision = "rev-1"),
            ),
        )
        assertEquals(
            "cached-sha",
            mergeCachedInfo(null, previous, MovieFileState(64, 100, "rev-1"))?.sha256,
        )
        assertEquals(
            "cached-sha",
            mergeCachedInfo(
                null,
                previous.copy(addedAt = 100, sizeBytes = 64),
                MovieFileState(64, 100, "rev-1"),
            )?.sha256,
        )
        assertNull(
            mergeCachedInfo(
                MediaInfo(name = "Changed"),
                previous.copy(addedAt = 100, sizeBytes = 64),
                MovieFileState(32, 100, "rev-1"),
            )?.sha256,
        )
        assertEquals(
            "cached-sha",
            mergeCachedInfo(
                MediaInfo(name = "Same"),
                previous.copy(addedAt = 0, sizeBytes = 64),
                MovieFileState(64, 500, "rev-1"),
            )?.sha256,
        )
    }

    @Test
    fun `inspectDefault reads media store revision from provider cursor`() = runTest {
        val file = folder.newFile("media.mp4").apply { writeText("0123456789") }
        val uri = Uri.parse("content://media/external/video/media/42")
        val provider = MovieProvider().apply {
            openFileResult = { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
            media = {
                MatrixCursor(
                    arrayOf(
                        MediaStore.Video.Media.DATE_MODIFIED,
                        MediaStore.Video.Media.GENERATION_MODIFIED,
                        MediaStore.Video.Media.SIZE,
                    ),
                ).apply { addRow(arrayOf<Any?>(10L, 2L, 10L)) }
            }
        }
        register(MediaStore.AUTHORITY, provider)
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Media"
        val coordinator = coordinator(inspectFile = null, readSha = { "media-hash" })

        awaitLaunches { coordinator.restoreLastMovie() }

        assertEquals("d:10|g:2|s:10", MovieSelectionStore.contentRevision.value)
        assertEquals("media-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals(uri, MovieSelectionStore.uri.value)
    }

    @Test
    fun `inspectDefault reads document timestamp and handles empty or failing cursors`() = runTest {
        val file = folder.newFile("doc.mp4").apply { writeText("0123456789") }
        val uri = Uri.parse("content://tests.movies/document/abc")
        val provider = MovieProvider().apply {
            openFileResult = { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
            lastModified = {
                MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED))
                    .apply { addRow(arrayOf<Any?>(123L)) }
            }
        }
        register("tests.movies", provider)
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Doc"
        val coordinator = coordinator(inspectFile = null, readSha = { "doc-hash" })

        awaitLaunches { coordinator.restoreLastMovie() }
        assertEquals("d:123|s:10", MovieSelectionStore.contentRevision.value)
        assertEquals("doc-hash", MovieSelectionStore.info.value?.sha256)

        // Empty timestamp cursor keeps the revision unknown.
        val emptyUri = Uri.parse("content://tests.movies/document/empty")
        MovieSelectionStore.clear()
        provider.lastModified = { MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED)) }
        SettingsStore.movieUri = emptyUri.toString()
        SettingsStore.movieName = "Empty"
        awaitLaunches { coordinator.restoreLastMovie() }
        assertEquals(emptyUri, MovieSelectionStore.uri.value)
        assertNull(MovieSelectionStore.contentRevision.value)
        assertEquals("doc-hash", MovieSelectionStore.info.value?.sha256)

        // Failing timestamp query is ignored and revision stays unknown.
        val failingUri = Uri.parse("content://tests.movies/document/failing")
        MovieSelectionStore.clear()
        provider.lastModified = { error("cursor failed") }
        SettingsStore.movieUri = failingUri.toString()
        SettingsStore.movieName = "Failing"
        awaitLaunches { coordinator.restoreLastMovie() }
        assertEquals(failingUri, MovieSelectionStore.uri.value)
        assertNull(MovieSelectionStore.contentRevision.value)

        // Null timestamp column is treated as unknown modified time.
        val nullUri = Uri.parse("content://tests.movies/document/null")
        MovieSelectionStore.clear()
        provider.lastModified = {
            MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED))
                .apply { addRow(arrayOf<Any?>(null)) }
        }
        SettingsStore.movieUri = nullUri.toString()
        SettingsStore.movieName = "Null"
        awaitLaunches { coordinator.restoreLastMovie() }
        assertEquals(nullUri, MovieSelectionStore.uri.value)
        assertNull(MovieSelectionStore.contentRevision.value)
    }

    @Test
    fun `inspectDefault handles media cursor empty and non positive fields`() = runTest {
        val file = folder.newFile("media2.mp4").apply { writeText("0123456789") }
        val uri = Uri.parse("content://media/external/video/media/43")
        val provider = MovieProvider().apply {
            openFileResult = { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) }
            media = {
                MatrixCursor(
                    arrayOf(
                        MediaStore.Video.Media.DATE_MODIFIED,
                        MediaStore.Video.Media.GENERATION_MODIFIED,
                        MediaStore.Video.Media.SIZE,
                    ),
                ).apply { addRow(arrayOf<Any?>(0L, 5L, 10L)) }
            }
        }
        register(MediaStore.AUTHORITY, provider)
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Media2"
        val coordinator = coordinator(inspectFile = null, readSha = { "media-hash" })

        awaitLaunches { coordinator.restoreLastMovie() }
        assertEquals("d:null|g:5|s:10", MovieSelectionStore.contentRevision.value)

        MovieSelectionStore.clear()
        provider.media = {
            MatrixCursor(
                arrayOf(
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media.GENERATION_MODIFIED,
                    MediaStore.Video.Media.SIZE,
                ),
            )
        }
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Media2"
        awaitLaunches { coordinator.restoreLastMovie() }
        assertNull(MovieSelectionStore.contentRevision.value)
    }

    @Test
    fun `inspectDefault forgets movie when provider cannot open descriptor`() = runTest {
        val uri = Uri.parse("content://tests.movies/document/unopenable")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "Gone", accessLost = false))
        val provider = MovieProvider().apply { openFileResult = { null } }
        register("tests.movies", provider)
        SettingsStore.movieUri = key
        SettingsStore.movieName = "Gone"
        var reads = 0
        val coordinator = coordinator(inspectFile = null, readSha = {
            reads++
            "must-not-read"
        })

        awaitLaunches { coordinator.restoreLastMovie() }

        assertNull(SettingsStore.movieUri)
        assertNull(SettingsStore.movieName)
        assertNull(MovieSelectionStore.uri.value)
        assertFalse(MovieSelectionStore.accessLost.value)
        assertTrue(mediaLibraryStore.movies.value.single().accessLost)
        assertEquals(0, reads)
    }

    private fun register(authority: String, provider: ContentProvider) {
        provider.attachInfo(
            ApplicationProvider.getApplicationContext(),
            ProviderInfo().apply { this.authority = authority },
        )
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    private class MovieProvider : ContentProvider() {
        var openFileResult: () -> ParcelFileDescriptor? = { null }
        var lastModified: () -> Cursor? = { null }
        var media: () -> Cursor? = { null }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = 0

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = openFileResult()

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val columns = projection?.toList().orEmpty()
            return when {
                columns.contains(MediaStore.Video.Media.GENERATION_MODIFIED) -> media()
                columns.contains(DocumentsContract.Document.COLUMN_LAST_MODIFIED) -> lastModified()
                else -> null
            }
        }
    }
}
