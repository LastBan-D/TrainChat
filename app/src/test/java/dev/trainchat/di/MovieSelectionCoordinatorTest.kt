package dev.trainchat.di

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.ShaProbeGuard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        MediaLibraryStore.resetForTests()
        MediaLibraryStore.init(context)
        MovieLibrary.clear()
    }

    @After
    fun tearDown() {
        MovieLibrary.clear()
        SettingsStore.movieUri = null
        SettingsStore.movieName = null
        MediaLibraryStore.resetForTests()
    }

    @Test
    fun `returning to A discards the first outstanding hash and reads A again`() = runTest {
        val a = folder.newFile("a.mp4").toUri()
        val b = folder.newFile("b.mp4").toUri()
        MediaLibraryStore.add(LibraryMovie(a.toString(), "A"))
        val old = CompletableDeferred<String>()
        val fresh = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            assertEquals(a, it)
            (if (++reads == 1) old else fresh).await()
        }

        MovieLibrary.select(a, "A")
        SettingsStore.movieUri = a.toString()
        coordinator.ensureMovieSha(a)
        runCurrent()
        MovieLibrary.select(b, "B")
        SettingsStore.movieUri = b.toString()
        MovieLibrary.select(a, "A again")
        SettingsStore.movieUri = a.toString()
        coordinator.ensureMovieSha(a)
        runCurrent()
        assertEquals(1, reads)
        old.complete("old-hash")
        runCurrent()
        assertEquals(2, reads)
        assertEquals("A again", MovieLibrary.name.value)
        assertNull(MovieLibrary.info.value?.sha256)
        assertNull(MediaLibraryStore.movies.value.single().sha256)
        assertFalse(MovieLibrary.probing.value)
        fresh.complete("new-hash")
        runCurrent()
        assertEquals("new-hash", MovieLibrary.info.value?.sha256)
    }

    @Test
    fun `reselecting the same URI while hashing reuses the active read`() = runTest {
        val uri = folder.newFile("a.mp4").toUri()
        MediaLibraryStore.add(LibraryMovie(uri.toString(), "A"))
        val hash = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            reads += 1
            hash.await()
        }
        MovieLibrary.select(uri, "A")
        SettingsStore.movieUri = uri.toString()
        coordinator.ensureMovieSha(uri)
        runCurrent()
        MovieLibrary.select(uri, "A again")
        coordinator.ensureMovieSha(uri)
        runCurrent()
        hash.complete("the-hash")
        runCurrent()
        assertEquals(1, reads)
        assertEquals("A again", MovieLibrary.name.value)
        assertEquals("the-hash", MovieLibrary.info.value?.sha256)
    }

    @Test
    fun `replacement at the same URI invalidates the old read`() = runTest {
        val file = folder.newFile("a.mp4").apply { writeText("old") }
        val uri = file.toUri()
        MediaLibraryStore.add(LibraryMovie(uri.toString(), "A", sizeBytes = file.length()))
        val firstHash = CompletableDeferred<String>()
        val newHash = CompletableDeferred<String>()
        var reads = 0
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            (if (++reads == 1) firstHash else newHash).await()
        }
        MovieLibrary.select(uri, "A")
        SettingsStore.movieName = "A"
        SettingsStore.movieUri = uri.toString()
        coordinator.ensureMovieSha(uri)
        runCurrent()

        file.writeText("a longer replacement")
        coordinator.selectPickedMovie(uri)
        MovieLibrary.probing.first { !it }
        assertEquals(1, reads)
        firstHash.complete("old-hash")
        runCurrent()
        assertEquals(2, reads)
        assertNull(MovieLibrary.info.value?.sha256)
        newHash.complete("replacement-hash")
        runCurrent()
        assertEquals("replacement-hash", MovieLibrary.info.value?.sha256)
        assertEquals("replacement-hash", MediaLibraryStore.movies.value.single().sha256)
    }

    @Test
    fun `startup restores the cached hash without a full read`() = runTest {
        val file = folder.newFile("a.mp4").apply { writeText("cached") }
        val uri = file.toUri()
        MediaLibraryStore.add(LibraryMovie(uri.toString(), "Cached", sizeBytes = file.length(), sha256 = "cached-hash"))
        SettingsStore.movieUri = uri.toString()
        val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
            error("Cached movie was read again")
        }
        coordinator.restoreLastMovie()
        val info = MovieLibrary.info.first { it?.sha256 != null }
        assertEquals(uri, MovieLibrary.uri.value)
        assertEquals("Cached", MovieLibrary.name.value)
        assertEquals("cached-hash", info?.sha256)
        assertFalse(MovieLibrary.probing.value)
    }
}
