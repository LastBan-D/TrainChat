package dev.trainchat.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore.Video.Media
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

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
    fun `scan fallback preserves a real name but a real rename wins`() {
        val original = LibraryMovie("content://media/external/video/media/7", "Clip")
        MediaLibraryStore.add(original)
        MediaLibraryStore.add(original.copy(name = "Video", fallbackName = true))
        assertEquals("Clip", MediaLibraryStore.movies.value.single().name)
        MediaLibraryStore.add(original.copy(name = "Video"))
        assertEquals("Video", MediaLibraryStore.movies.value.single().name)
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
    fun `selected document grant survives deduplication until the selection changes`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse(documentUri)
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        MediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "fixture.mp4", sha256 = "same"))
        MediaLibraryStore.setSelectedGrant(documentUri)

        MediaLibraryStore.add(LibraryMovie(uri = mediaUri, name = "fixture.mp4", sha256 = "same"))
        assertEquals(mediaUri, MediaLibraryStore.movies.value.single().uri)
        assertTrue(MediaLibraryStore.hasPersistedAccess(documentUri))

        MediaLibraryStore.setSelectedGrant(mediaUri)
        assertFalse(MediaLibraryStore.hasPersistedAccess(documentUri))
    }

    @Test
    fun `evicted document is retained if it is selected again during a picker probe`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.contentResolver.takePersistableUriPermission(Uri.parse(documentUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        MediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "fixture.mp4", addedAt = 1))
        MediaLibraryStore.setSelectedGrant(documentUri)

        val replacements = (1..100).map {
            LibraryMovie(uri = "content://media/external/video/media/$it", name = "$it.mp4", addedAt = 2)
        }
        MediaLibraryStore.addAll(replacements)
        assertTrue(MediaLibraryStore.movies.value.none { it.uri == documentUri })
        assertTrue(MediaLibraryStore.hasPersistedAccess(documentUri))

        MediaLibraryStore.retainProbeGrant(documentUri)
        MediaLibraryStore.setSelectedGrant(mediaUri)
        MediaLibraryStore.setSelectedGrant(documentUri)
        MediaLibraryStore.releaseProbeGrant(documentUri)
        assertTrue(MediaLibraryStore.hasPersistedAccess(documentUri))

        MediaLibraryStore.setSelectedGrant(null)
        assertFalse(MediaLibraryStore.hasPersistedAccess(documentUri))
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
    fun `provider failure preserves full library and successful retry refreshes it`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider = registerMediaProvider(context).apply { externalMovieId = 101L }
        MediaLibraryStore.addAll(
            (1L..100L).map { id ->
                LibraryMovie("${Media.EXTERNAL_CONTENT_URI}/$id", "stored.mp4", addedAt = 1, lastPlayedAt = id)
            },
        )
        val stored = MediaLibraryStore.movies.value
        val foundUri = "${Media.EXTERNAL_CONTENT_URI}/101"
        // The external query succeeds before the internal provider returns no cursor.
        assertFalse(MediaStoreScanner.refreshLibrary(context) { true })
        assertEquals(stored, MediaLibraryStore.movies.value)

        provider.internalAvailable = true
        assertTrue(MediaStoreScanner.refreshLibrary(context) { true })
        assertEquals(foundUri, MediaLibraryStore.movies.value.single().uri)
    }

    @Test
    fun `full access granted during scan only allows pruning on next refresh`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        var fullAccess = false
        registerMediaProvider(context).apply {
            internalAvailable = true
            onExternalQuery = { fullAccess = true }
        }
        val stored = LibraryMovie(mediaUri, "stored.mp4", addedAt = 1, sizeBytes = 20L)
        MediaLibraryStore.add(stored)

        assertFalse(MediaStoreScanner.refreshLibrary(context) { fullAccess })
        assertTrue(fullAccess)
        assertEquals(listOf(stored), MediaLibraryStore.movies.value)

        assertFalse(MediaStoreScanner.refreshLibrary(context) { fullAccess })
        assertTrue(MediaLibraryStore.movies.value.isEmpty())
    }

    private fun registerMediaProvider(context: Context) = TestMediaProvider().apply {
        val authority = checkNotNull(Media.EXTERNAL_CONTENT_URI.authority)
        attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, this)
    }

    private class TestMediaProvider : ContentProvider() {
        var externalMovieId: Long? = null
        var internalAvailable = false
        var onExternalQuery: () -> Unit = {}

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): MatrixCursor? {
            if (uri == Media.INTERNAL_CONTENT_URI && !internalAvailable) return null
            return MatrixCursor(arrayOf(Media._ID, Media.DISPLAY_NAME, Media.DURATION, Media.SIZE, Media.DATE_ADDED)).apply {
                if (uri == Media.EXTERNAL_CONTENT_URI) {
                    onExternalQuery()
                    externalMovieId?.let { addRow(arrayOf<Any>(it, "new.mp4", 100L, 20L, 1L)) }
                }
            }
        }

        override fun getType(uri: Uri) = null
        override fun insert(uri: Uri, values: ContentValues?) = error("Unexpected insert")
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("Unexpected delete")
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ) = error("Unexpected update")
    }

    @Test
    fun `changed revision at same URI invalidates cached hash before deduplication`() {
        val oldSha = "a".repeat(64)
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = oldSha,
                addedAt = 100L,
                lastPlayedAt = 150L,
                contentRevision = "d:1|g:1|s:100",
            ),
        )
        MediaLibraryStore.add(
            LibraryMovie(
                uri = documentUri,
                name = "other.mp4",
                sizeBytes = 100L,
                sha256 = "other".repeat(12) + "abcd",
                contentRevision = "d:1|g:1|s:100",
            ),
        )
        assertEquals(2, MediaLibraryStore.movies.value.size)

        MediaLibraryStore.reconcileScan(
            listOf(
                LibraryMovie(
                    uri = mediaUri,
                    name = "film.mp4",
                    sizeBytes = 100L,
                    addedAt = 300L,
                    contentRevision = "d:2|g:2|s:100",
                ),
            ),
            staleUris = emptySet(),
        )
        val movies = MediaLibraryStore.movies.value
        val updated = movies.first { it.uri == mediaUri }
        val other = movies.first { it.uri == documentUri }
        assertNull("replaced bytes must not keep the old fingerprint", updated.sha256)
        assertEquals("d:2|g:2|s:100", updated.contentRevision)
        assertEquals(100L, updated.addedAt)
        assertEquals(150L, updated.lastPlayedAt)
        assertEquals("other URI keeps its own fingerprint", "other".repeat(12) + "abcd", other.sha256)
    }

    @Test
    fun `same revision preserves cached hash and ordering metadata`() {
        val sha = "b".repeat(64)
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = sha,
                addedAt = 100L,
                lastPlayedAt = 150L,
                contentRevision = "d:1|g:1|s:100",
            ),
        )
        MediaLibraryStore.reconcileScan(
            listOf(
                LibraryMovie(
                    uri = mediaUri,
                    name = "film.mp4",
                    sizeBytes = 100L,
                    addedAt = 900L,
                    contentRevision = "d:1|g:1|s:100",
                ),
            ),
            staleUris = emptySet(),
        )
        val movie = MediaLibraryStore.movies.value.single()
        assertEquals(sha, movie.sha256)
        assertEquals(100L, movie.addedAt)
        assertEquals(150L, movie.lastPlayedAt)
    }

    @Test
    fun `discarding a cached hash preserves library ordering metadata`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = "old-hash",
                addedAt = 100L,
                lastPlayedAt = 150L,
                contentRevision = "d:1|g:1|s:100",
            ),
        )

        MediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "film.mp4",
            info = MediaInfo(name = "film.mp4", sizeBytes = 100L, sha256 = null),
            discardCachedHash = true,
            contentRevision = "d:1|g:1|s:100",
        )

        val movie = MediaLibraryStore.movies.value.single()
        assertNull(movie.sha256)
        assertEquals(100L, movie.addedAt)
        assertEquals(150L, movie.lastPlayedAt)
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
    fun `merged duplicate keeps retained uri revision and hash across rescan`() {
        val sha = "c".repeat(64)
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = sha,
                contentRevision = "media:1",
            ),
        )
        MediaLibraryStore.add(
            LibraryMovie(
                uri = documentUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = sha,
                contentRevision = "document:9",
            ),
        )
        val merged = MediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, merged.uri)
        assertEquals("media:1", merged.contentRevision)
        assertEquals(sha, merged.sha256)

        MediaLibraryStore.reconcileScan(
            listOf(
                LibraryMovie(
                    uri = mediaUri,
                    name = "film.mp4",
                    sizeBytes = 100L,
                    contentRevision = "media:1",
                ),
            ),
            staleUris = emptySet(),
        )
        val scanned = MediaLibraryStore.movies.value.single()
        assertEquals(sha, scanned.sha256)
        assertEquals("media:1", scanned.contentRevision)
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
        assertEquals("uri:$mediaUri", MediaLibraryStore.identityOf(movie))
        assertTrue(MediaLibraryStore.movies.value.isEmpty())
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
