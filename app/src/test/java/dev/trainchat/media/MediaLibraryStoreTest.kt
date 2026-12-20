package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.proto.MediaInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Регрессия прогона 12.12: один файл, доступный по MediaStore- и
 * DocumentsProvider-URI, объединяются только после подтверждения SHA-256.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaLibraryStoreTest {

    private val mediaUri = "content://media/external/video/media/21"
    private val documentUri = "content://com.android.providers.media.documents/document/video%3A21"

    @Before
    fun setUp() {
        MediaLibraryStore.resetForTests()
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
            .edit().clear().commit()
        MediaLibraryStore.init(context)
    }

    @After
    fun tearDown() {
        MediaLibraryStore.resetForTests()
    }

    @Test
    fun `same file via two uris becomes one record`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "big_test.mp4", sizeBytes = 157_286_400L, sha256 = "same"),
        )
        MediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "big_test.mp4", sizeBytes = 157_286_400L, sha256 = "same"),
        )

        val movies = MediaLibraryStore.movies.value
        assertEquals(1, movies.size)
        // Предпочитаем MediaStore-URI: он читается без SAF-гранта.
        assertEquals(mediaUri, movies.single().uri)
        assertEquals(157_286_400L, movies.single().sizeBytes)
    }

    @Test
    fun `different files with same name and size stay separate across scans`() {
        repeat(3) {
            MediaLibraryStore.addAll(
                listOf(
                    LibraryMovie(uri = mediaUri, name = "test.mp4", sizeBytes = 1_000_000L),
                    LibraryMovie(uri = documentUri, name = "test.mp4", sizeBytes = 1_000_000L),
                ),
            )
        }

        assertEquals(2, MediaLibraryStore.movies.value.size)
        assertEquals(setOf(mediaUri, documentUri), MediaLibraryStore.movies.value.map { it.uri }.toSet())
    }

    @Test
    fun `sha256 wins over different name`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "old_name.mp4", sizeBytes = 5L, sha256 = "abc"),
        )
        MediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "new_name.mp4", sizeBytes = 5L, sha256 = "abc"),
        )

        val movie = MediaLibraryStore.movies.value.single()
        assertEquals("new_name.mp4", movie.name)
        assertEquals("abc", movie.sha256)
    }

    @Test
    fun `different sha256 keeps records apart`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "film.mp4", sizeBytes = 10L, sha256 = "aaa"),
        )
        MediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "film.mp4", sizeBytes = 10L, sha256 = "bbb"),
        )

        assertEquals(2, MediaLibraryStore.movies.value.size)
    }

    @Test
    fun `different size keeps records apart`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "film.mp4", sizeBytes = 10L),
        )
        MediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "film.mp4", sizeBytes = 20L),
        )

        assertEquals(2, MediaLibraryStore.movies.value.size)
    }

    @Test
    fun `same name and size without hashes is not proof of duplicate`() {
        MediaLibraryStore.add(LibraryMovie(uri = mediaUri, name = "film.mp4", sizeBytes = 10L))
        MediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "film.mp4", sizeBytes = 10L))

        assertEquals(2, MediaLibraryStore.movies.value.size)
    }

    @Test
    fun `temporary scan failure does not mark existing media entries stale`() {
        val stale = MediaStoreScanner.staleMediaStoreUris(
            existing = listOf(mediaUri, documentUri),
            found = emptyList(),
            scanComplete = false,
        )

        assertTrue(stale.isEmpty())
    }

    @Test
    fun `complete scan prunes only missing MediaStore entries`() {
        val stale = MediaStoreScanner.staleMediaStoreUris(
            existing = listOf(mediaUri, documentUri),
            found = emptyList(),
            scanComplete = true,
        )

        assertEquals(listOf(mediaUri), stale)
    }

    @Test
    fun `full refresh adds found videos after pruning stale entries`() {
        val staleEntries = (0 until 100).map { index ->
            "content://media/external/video/media/$index"
        }
        MediaLibraryStore.addAll(
            staleEntries.map { uri -> LibraryMovie(uri = uri, name = "deleted.mp4") },
        )
        val newlyFound = LibraryMovie(
            uri = "content://media/external/video/media/200",
            name = "new.mp4",
            addedAt = Long.MAX_VALUE,
        )

        val stale = MediaStoreScanner.staleMediaStoreUris(
            existing = MediaLibraryStore.movies.value.map { it.uri },
            found = listOf(newlyFound.uri),
            scanComplete = true,
        )
        MediaLibraryStore.reconcileScan(listOf(newlyFound), stale.toSet())

        assertEquals(listOf(newlyFound), MediaLibraryStore.movies.value)
    }

    @Test
    fun `upsertInfo merges by content when uri differs`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "big_test.mp4",
                sizeBytes = 157_286_400L,
                sha256 = "abc",
                lastPlayedAt = 42L,
            ),
        )

        MediaLibraryStore.upsertInfo(
            Uri.parse(documentUri),
            name = "big_test.mp4",
            info = MediaInfo(sizeBytes = 157_286_400L, durationMs = 123_000L, sha256 = "abc"),
        )

        val movie = MediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, movie.uri)
        assertEquals(123_000L, movie.durationMs)
        assertEquals("abc", movie.sha256)
        assertEquals(42L, movie.lastPlayedAt)
    }

    @Test
    fun `upsertInfo keeps good name when probe failed`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "Good name.mp4", sizeBytes = 10L),
        )

        MediaLibraryStore.upsertInfo(Uri.parse(mediaUri), name = null, info = null)

        assertEquals("Good name.mp4", MediaLibraryStore.movies.value.single().name)
    }

    @Test
    fun `legacy entries with matching metadata are retained on init`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val json = """[
            {"uri":"$mediaUri","name":"test.mp4","sizeBytes":1000,"addedAt":1},
            {"uri":"$documentUri","name":"test.mp4","sizeBytes":1000,"addedAt":2}
        ]"""
        // resetForTests уже отключил store: кладём «старый» файл до init.
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
            .edit().putString("movies_json", json).commit()
        MediaLibraryStore.resetForTests()
        MediaLibraryStore.init(context)

        assertEquals(2, MediaLibraryStore.movies.value.size)
        assertEquals(setOf(mediaUri, documentUri), MediaLibraryStore.movies.value.map { it.uri }.toSet())
    }

    @Test
    fun `markPlayed and remove work by uri`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "test.mp4", sizeBytes = 1000L),
        )

        MediaLibraryStore.markPlayed(Uri.parse(mediaUri), atMillis = 777L)
        assertEquals(777L, MediaLibraryStore.movies.value.single().lastPlayedAt)

        MediaLibraryStore.remove(Uri.parse(mediaUri))
        assertTrue(MediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `record without metadata is keyed by uri`() {
        val movie = LibraryMovie(uri = mediaUri, name = "unknown.mp4")
        assertTrue(MediaLibraryStore.identityOf(movie).startsWith("uri:"))
        assertEquals(mediaUri, MediaLibraryStore.movies.value.firstOrNull()?.uri ?: mediaUri)
        assertNull(MediaLibraryStore.movies.value.firstOrNull())
    }

    @Test
    fun `broken json in prefs does not crash init`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Битые данные в SharedPreferences: init обязан пережить их через
        // runCatching и открыть пустую библиотеку, а не упасть.
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
            .edit().putString("movies_json", "{ это не JSON [").commit()
        MediaLibraryStore.resetForTests()

        MediaLibraryStore.init(context)

        assertTrue(MediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `library never grows past max items`() {
        // 101 уникальная запись: без метаданных ключ — URI, слиться не с чем,
        // поэтому список упирается в MAX_ITEMS (100), а не в дедупликацию.
        repeat(101) { index ->
            MediaLibraryStore.add(
                LibraryMovie(
                    uri = "content://media/external/video/media/$index",
                    name = "movie_$index.mp4",
                ),
            )
        }

        assertEquals(100, MediaLibraryStore.movies.value.size)
        // Лимит не «съедает» повторы: каждая запись уникальна.
        assertEquals(100, MediaLibraryStore.movies.value.map { it.uri }.distinct().size)
    }

    @Test
    fun `repeated upsert keeps one record and stable order`() {
        MediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "first.mp4", sizeBytes = 10L, addedAt = 1_000L),
        )
        MediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "second.mp4", sizeBytes = 20L, addedAt = 2_000L),
        )

        repeat(3) {
            MediaLibraryStore.upsertInfo(
                Uri.parse(mediaUri),
                name = "first.mp4",
                info = MediaInfo(sizeBytes = 10L, durationMs = 5_000L, sha256 = "aaa"),
            )
        }

        val movies = MediaLibraryStore.movies.value
        // Повторный upsert не плодит дублей и не меняет состав списка.
        assertEquals(2, movies.size)
        // Сортировка по свежести: second.mp4 новее (addedAt=2000) и идёт первым.
        assertEquals(documentUri, movies[0].uri)
        assertEquals(mediaUri, movies[1].uri)
        // Данные обновились ровно один раз, addedAt исходной записи сохранён.
        assertEquals(5_000L, movies[1].durationMs)
        assertEquals(1_000L, movies[1].addedAt)
        assertEquals("aaa", movies[1].sha256)
    }
}
