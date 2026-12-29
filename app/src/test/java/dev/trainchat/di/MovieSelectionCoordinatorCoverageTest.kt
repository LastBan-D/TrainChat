package dev.trainchat.di

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import kotlinx.coroutines.job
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

/** Branch coverage for movie selection, revalidation and cached metadata merging. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MovieSelectionCoordinatorCoverageTest {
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

    private fun TestScope.coordinator(
        inspectFile: (suspend (android.net.Uri) -> MovieFileState?)? = { MovieFileState(16, 100, "rev-1") },
        readSha: suspend (android.net.Uri) -> String? = { "fresh-hash" },
    ) = MovieSelectionCoordinator(
        context,
        this,
        MovieProbeTokens(),
        ShaProbeGuard(),
        inspectFile = inspectFile,
        readSha = readSha,
    )

    @Test
    fun `mergeCachedInfo reuses cached hash only when content is unchanged`() {
        val previous = LibraryMovie(
            uri = "content://movie/a",
            name = "A",
            sizeBytes = 16,
            durationMs = 3_000,
            addedAt = 100,
            sha256 = "cached-sha",
            contentRevision = "rev-1",
        )
        val file = MovieFileState(size = 16, modifiedAt = 100, revision = "rev-1")
        val base = MediaInfo(name = "Fresh", sizeBytes = 16, durationMs = 3_000)

        assertEquals(
            MediaInfo(name = "A", sizeBytes = 16, durationMs = 3_000, sha256 = "cached-sha"),
            mergeCachedInfo(null, previous, file),
        )
        assertEquals(base.copy(sha256 = "verified"), mergeCachedInfo(base.copy(sha256 = "verified"), previous, file))
        assertEquals(base, mergeCachedInfo(base, null, file))
        assertEquals(
            base,
            mergeCachedInfo(base, previous.copy(sha256 = null), file),
        )
        assertEquals(
            base,
            mergeCachedInfo(base, previous, file.copy(modifiedAt = 200, size = 16)),
        )
        assertNull(
            mergeCachedInfo(null, previous, MovieFileState(size = 32, modifiedAt = 100, revision = "rev-1")),
        )
        assertEquals(
            base.copy(sizeBytes = 32),
            mergeCachedInfo(base.copy(sizeBytes = 32), previous, MovieFileState(size = 32, modifiedAt = 100, revision = "rev-1")),
        )
    }

    @Test
    fun `ensureMovieSha skips unknown uri cached hash and active picker probe`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        val key = uri.toString()
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            "forced-hash"
        })

        coordinator.ensureMovieSha(uri)
        assertEquals("unknown uri must not be probed", 0, reads)

        mediaLibraryStore.add(LibraryMovie(key, "A", sha256 = "cached-hash"))
        coordinator.ensureMovieSha(uri)
        assertEquals("cached hash must not be recomputed", 0, reads)

        MovieSelectionStore.select(uri, "A", MediaInfo(sha256 = "cached-hash"), "rev-1")
        SettingsStore.movieUri = key
        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        assertEquals(1, reads)
        assertEquals("forced-hash", MovieSelectionStore.info.value?.sha256)
        assertEquals("forced-hash", mediaLibraryStore.movies.value.single().sha256)

        val tokens = MovieProbeTokens()
        val token = tokens.next(key)
        val guarded = MovieSelectionCoordinator(context, this, tokens, ShaProbeGuard()) {
            reads++
            "picker-hash"
        }
        guarded.ensureMovieSha(uri, force = true)
        runCurrent()
        assertEquals("active picker probe already computes the sha", 1, reads)
        tokens.finish(key, token)
    }

    @Test
    fun `ensureMovieSha ignores null hash reads and publishes only to matching selection`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        val other = folder.newFile("b.mp4").toUri()
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "A"))
        MovieSelectionStore.select(uri, "A")
        SettingsStore.movieUri = uri.toString()
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            when (reads) {
                1 -> null
                2 -> "second-hash"
                else -> "third-hash"
            }
        })

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        assertEquals(1, reads)
        assertNull(mediaLibraryStore.movies.value.single().sha256)

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        assertEquals(2, reads)
        assertEquals("second-hash", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("second-hash", MovieSelectionStore.info.value?.sha256)

        mediaLibraryStore.add(LibraryMovie(other.toString(), "B"))
        MovieSelectionStore.select(other, "B")
        SettingsStore.movieUri = other.toString()
        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        assertEquals(3, reads)
        assertEquals("second-hash", mediaLibraryStore.movies.value.first { it.uri == uri.toString() }.sha256)
        assertNull("unselected uri must not change selection info", MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `ensureMovieSha drops a stale read when library entry revision changes`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-1"))
        MovieSelectionStore.select(uri, "A", contentRevision = "rev-1")
        SettingsStore.movieUri = key
        val first = CompletableDeferred<String>()
        val second = CompletableDeferred<String>()
        var reads = 0
        val coordinator = coordinator(readSha = { (if (++reads == 1) first else second).await() })

        coordinator.ensureMovieSha(uri, force = true)
        runCurrent()
        mediaLibraryStore.addAll(listOf(LibraryMovie(key, "A", addedAt = 1, contentRevision = "rev-2")))
        first.complete("stale-hash")
        runCurrent()
        assertEquals(2, reads)
        assertNull("stale hash must not be published", mediaLibraryStore.movies.value.single().sha256)
        second.complete("fresh-hash")
        runCurrent()
        assertEquals("fresh-hash", mediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `selectLibraryMovie reports access lost until the grant is restored`() = runTest {
        val uri = Uri.parse("content://com.example.documents/document/movie")
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", accessLost = true))
        val hash = CompletableDeferred<String>()
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            hash.await()
        })

        coordinator.selectLibraryMovie(uri, "A", MediaInfo(name = "A", sha256 = "old-hash"), "rev-1")
        runCurrent()
        assertFalse(MovieSelectionStore.accessLost.value)
        assertNull(MovieSelectionStore.uri.value)
        assertEquals(0, reads)

        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        coordinator.selectLibraryMovie(uri, "A", MediaInfo(name = "A", sha256 = "old-hash"), "rev-1")
        MovieSelectionStore.uri.first { it == uri }
        runCurrent()
        assertEquals(1, reads)
        assertNull("cached hash must be cleared before revalidation", mediaLibraryStore.movies.value.single().sha256)
        assertNull(MovieSelectionStore.info.value?.sha256)

        hash.complete("restored-hash")
        val info = MovieSelectionStore.info.first { it?.sha256 == "restored-hash" }
        runCurrent()

        assertEquals("restored-hash", info?.sha256)
        assertEquals("restored-hash", mediaLibraryStore.movies.value.single().sha256)
        assertEquals("rev-1", MovieSelectionStore.contentRevision.value)
    }

    @Test
    fun `syncSelectedMovie ignores other uris and reacts to revision and hash changes`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        val other = folder.newFile("b.mp4").toUri()
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "A"))
        var reads = 0
        val coordinator = coordinator(readSha = {
            reads++
            "revalidated-$reads"
        })
        MovieSelectionStore.select(
            uri,
            "A",
            MediaInfo(name = "A", sha256 = "sha-1"),
            "rev-1",
        )
        SettingsStore.movieUri = uri.toString()
        runCurrent()

        coordinator.syncSelectedMovie(other, "B", MediaInfo(sha256 = "sha-b"), "rev-b")
        runCurrent()
        assertEquals("other uri must not trigger probes or updates", 0, reads)
        assertEquals("sha-1", MovieSelectionStore.info.value?.sha256)

        coordinator.syncSelectedMovie(uri, "A2", MediaInfo(sha256 = null), "rev-2")
        runCurrent()
        assertEquals(1, reads)
        assertEquals("A2", SettingsStore.movieName)
        assertEquals("rev-2", MovieSelectionStore.contentRevision.value)

        coordinator.syncSelectedMovie(uri, "A2", MediaInfo(sha256 = "sha-3"), "rev-2")
        runCurrent()
        assertEquals("sha-3", MovieSelectionStore.info.value?.sha256)
        assertEquals(1, reads)

        coordinator.syncSelectedMovie(uri, "A2", MediaInfo(sha256 = null), "rev-2")
        runCurrent()
        assertEquals(2, reads)
    }

    @Test
    fun `restoreLastMovie forgets unavailable movie and clears settings`() = runTest {
        val uri = Uri.parse("content://com.example.documents/document/gone")
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "Gone", accessLost = true))
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Gone"
        val coordinator = coordinator(inspectFile = { null })

        coordinator.restoreLastMovie()
        coroutineContext.job.children.toList().forEach { it.join() }
        assertFalse(MovieSelectionStore.accessLost.value)
        runCurrent()

        assertNull(SettingsStore.movieUri)
        assertNull(SettingsStore.movieName)
        assertNull(MovieSelectionStore.uri.value)
        assertTrue(mediaLibraryStore.movies.value.single().accessLost)
    }

    @Test
    fun `restoreLastMovie abandons inspection when saved selection changes`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        val other = folder.newFile("b.mp4").toUri()
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "A"))
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "A"
        val gate = CompletableDeferred<MovieFileState>()
        val coordinator = coordinator(inspectFile = { gate.await() })

        coordinator.restoreLastMovie()
        runCurrent()
        SettingsStore.movieUri = other.toString()
        gate.complete(MovieFileState(16, 100, "rev-1"))
        runCurrent()

        assertNull("changed settings must discard the inspection", MovieSelectionStore.uri.value)
    }

    @Test
    fun `failed picker resumes the cancelled hash of the restored movie once`() = runTest {
        val uri = folder.newFile("resume.mp4").toUri()
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A"))
        MovieSelectionStore.select(uri, "A")
        SettingsStore.movieUri = key
        val inspection = CompletableDeferred<MovieFileState?>()
        val first = CompletableDeferred<String>()
        var reads = 0
        val coordinator = coordinator(
            inspectFile = { inspection.await() },
            readSha = { if (++reads == 1) first.await() else "fresh" },
        )
        coordinator.ensureMovieSha(uri)
        runCurrent()
        coordinator.selectPickedMovie(Uri.parse("content://example/missing"))
        runCurrent()
        inspection.complete(null)
        MovieSelectionStore.probing.first { !it }
        runCurrent()
        assertEquals(uri, MovieSelectionStore.uri.value)
        assertEquals("fresh", MovieSelectionStore.info.value?.sha256)
        assertEquals(2, reads)
    }

    @Test
    fun `restore ignores cached sha during metadata and byte reads`() = runTest {
        val uri = folder.newFile("restore.mp4").toUri()
        val key = uri.toString()
        mediaLibraryStore.add(LibraryMovie(key, "A", sha256 = "old", contentRevision = "rev"))
        SettingsStore.movieUri = key
        val metadata = CompletableDeferred<MediaInfo?>()
        val hash = CompletableDeferred<String>()
        val coordinator = MovieSelectionCoordinator(
            context,
            this,
            MovieProbeTokens(),
            ShaProbeGuard(),
            inspectFile = { MovieFileState(16, 100, "rev") },
            readSha = { hash.await() },
            restoreProbe = { _, _ -> metadata.await() },
        )
        coordinator.restoreLastMovie()
        runCurrent()
        assertEquals(uri, MovieSelectionStore.uri.value)
        repeat(2) {
            coordinator.syncSelectedMovie(uri, "A", MediaInfo(sha256 = "old"), "rev")
            assertNull(MovieSelectionStore.info.value?.sha256)
            metadata.complete(MediaInfo(name = "A"))
            runCurrent()
        }
        hash.complete("fresh")
        runCurrent()
        assertEquals("fresh", MovieSelectionStore.info.value?.sha256)
    }

    @Test
    fun `selectPickedMovie restores previous selection when file is unavailable`() = runTest {
        val previousUri = folder.newFile("previous.mp4").toUri()
        val missingUri = Uri.parse("content://com.example.documents/document/missing")
        MovieSelectionStore.select(
            previousUri,
            "Previous",
            MediaInfo(name = "Previous", sha256 = "prev-sha"),
            "prev-rev",
        )
        SettingsStore.movieUri = previousUri.toString()
        SettingsStore.movieName = "Previous"
        mediaLibraryStore.add(LibraryMovie(missingUri.toString(), "Missing"))
        val coordinator = coordinator(inspectFile = { null })

        coordinator.selectPickedMovie(missingUri)
        MovieSelectionStore.probing.first { !it }
        runCurrent()

        assertEquals(previousUri, MovieSelectionStore.uri.value)
        assertEquals("Previous", MovieSelectionStore.name.value)
        assertEquals("prev-sha", MovieSelectionStore.info.value?.sha256)
        assertEquals(previousUri.toString(), SettingsStore.movieUri)
        assertTrue(mediaLibraryStore.movies.value.single().accessLost)
    }

    @Test
    fun `selectPickedMovie clears selection when unavailable and nothing was selected`() = runTest {
        val missingUri = Uri.parse("content://com.example.documents/document/first-missing")
        val coordinator = coordinator(inspectFile = { null })
        var selected = false

        coordinator.selectPickedMovie(missingUri) { selected = true }
        MovieSelectionStore.probing.first { !it }
        runCurrent()

        assertNull(MovieSelectionStore.uri.value)
        assertNull(SettingsStore.movieUri)
        assertFalse(MovieSelectionStore.probing.value)
        assertFalse(selected)
    }

    @Test
    fun `releaseGrantUnlessSelected ignores a revoked file without selection`() = runTest {
        val uri = Uri.parse("content://com.example.documents/document/revoked")
        mediaLibraryStore.add(LibraryMovie(uri.toString(), "Revoked", accessLost = true))
        coordinator().releaseGrantUnlessSelected(uri.toString())

        assertFalse(MovieSelectionStore.accessLost.value)
    }

    @Test
    fun `inspectDefault restores a real file using platform file descriptor inspection`() = runTest {
        val file = folder.newFile("real.mp4").apply { writeText("payload") }
        val uri = file.toUri()
        SettingsStore.movieUri = uri.toString()
        SettingsStore.movieName = "Real"
        val coordinator = coordinator(inspectFile = null, readSha = { "default-hash" })

        coordinator.restoreLastMovie()
        val info = MovieSelectionStore.info.first { it?.sha256 == "default-hash" }
        runCurrent()

        assertEquals(uri, MovieSelectionStore.uri.value)
        assertEquals("default-hash", info?.sha256)
    }
}
