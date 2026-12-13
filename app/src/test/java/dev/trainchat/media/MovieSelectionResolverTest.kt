package dev.trainchat.media

import android.net.Uri
import dev.trainchat.di.MovieFileState
import dev.trainchat.di.mergeCachedInfo
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Регрессия A6b: picker-путь обязан публиковать имя до хеша и всё равно
 * считать SHA-256 (от него зависят выбор по хешу и проверка расхождения).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MovieSelectionResolverTest {

    @Test
    fun cachedShaSurvivesUnavailableMetadataWithoutReadingTheFileAgain() = runBlocking {
        val uri = Uri.parse("content://film/cached")
        val previous = LibraryMovie(uri.toString(), "film.mp4", sizeBytes = 10, sha256 = "stored")
        var shaReads = 0
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> mergeCachedInfo(null, previous, MovieFileState(10, null)) },
            probeSha256 = {
                shaReads++
                "new"
            },
        )

        val result = resolver.resolve(uri, null) { true }

        assertEquals("film.mp4", result?.name)
        assertEquals("stored", result?.sha256)
        assertEquals(0, shaReads)
        assertNull(mergeCachedInfo(null, previous, MovieFileState(11, null)))
    }

    @Test
    fun publishesMetadataBeforeShaAndStillRequestsHash() = runBlocking {
        var shaRequested = false
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> MediaInfo(name = "film.mp4", sizeBytes = 10) },
            probeSha256 = {
                shaRequested = true
                "abc123"
            },
        )

        var published: MediaInfo? = null
        val result = resolver.resolve(Uri.parse("content://film/1"), null) { metadata ->
            published = metadata
            assertFalse("SHA не должен считаться до публикации метаданных", shaRequested)
            true
        }

        assertEquals("film.mp4", published?.name)
        assertTrue("SHA-256 обязан запрашиваться", shaRequested)
        assertEquals("abc123", result?.sha256)
        assertEquals("film.mp4", result?.name)
        assertEquals(10L, result?.sizeBytes)
    }

    @Test
    fun staleSelectionSkipsSha() = runBlocking {
        var shaRequested = false
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> MediaInfo(name = "old.mp4") },
            probeSha256 = {
                shaRequested = true
                "abc"
            },
        )

        val result = resolver.resolve(Uri.parse("content://film/old"), null) { false }

        assertFalse("Устаревший выбор не должен тратить время на SHA", shaRequested)
        assertEquals("old.mp4", result?.name)
        assertNull(result?.sha256)
    }

    @Test
    fun shaFailureKeepsMetadata() = runBlocking {
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> MediaInfo(name = "film.mp4") },
            probeSha256 = { null },
        )

        val result = resolver.resolve(Uri.parse("content://film/2"), null) { true }

        assertEquals("film.mp4", result?.name)
        assertNull(result?.sha256)
    }

    @Test
    fun metadataFailureStillPublishesAndCountsSha() = runBlocking {
        var published = false
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> throw IllegalStateException("probe сломался") },
            probeSha256 = { "abc" },
        )

        val result = resolver.resolve(Uri.parse("content://film/3"), null) {
            published = true
            true
        }

        assertTrue("Сбой probe не должен срывать публикацию", published)
        assertEquals("abc", result?.sha256)
    }

    @Test
    fun shaExceptionKeepsMetadata() = runBlocking {
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> MediaInfo(name = "film.mp4", sizeBytes = 42) },
            probeSha256 = { throw IllegalStateException("чтение сломалось") },
        )

        val result = resolver.resolve(Uri.parse("content://film/4"), null) { true }

        assertEquals("film.mp4", result?.name)
        assertEquals(42L, result?.sizeBytes)
        assertNull(result?.sha256)
    }

    @Test
    fun cancellationIsNotSwallowed() = runBlocking {
        val resolver = MovieSelectionResolver(
            probeMetadata = { _, _ -> MediaInfo(name = "film.mp4") },
            probeSha256 = { throw CancellationException("отмена") },
        )

        try {
            resolver.resolve(Uri.parse("content://film/5"), null) { true }
            fail("CancellationException должен пробрасываться")
        } catch (_: CancellationException) {
            // ожидаемо
        }
    }
}
