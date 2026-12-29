package dev.trainchat.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore.Video.Media
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

    private suspend fun awaitGrantRelease() {
        withTimeout(5_000) {
            while (mediaLibraryStore.hasPersistedAccess(documentUri)) delay(10)
        }
        assertFalse(mediaLibraryStore.hasPersistedAccess(documentUri))
    }

    @Test
    fun `scan restores only accessible media rows and keeps inaccessible documents`() {
        val unavailable = LibraryMovie(documentUri, "Document", accessLost = true)
        val media = LibraryMovie(mediaUri, "Film", accessLost = true)
        val other = media.copy(uri = "$mediaUri-2")
        mediaLibraryStore.addAll(listOf(unavailable, media, other))
        mediaLibraryStore.reconcileScan(
            listOf(media.copy(accessLost = false), other, unavailable),
            emptySet(),
        )
        val movies = mediaLibraryStore.movies.value.associateBy { it.uri }
        assertFalse(movies.getValue(mediaUri).accessLost)
        assertTrue(movies.getValue(other.uri).accessLost)
        assertTrue(movies.getValue(documentUri).accessLost)
    }

    @Test
    fun `unreadable duplicate cannot replace accessible copy even when selected`() {
        mediaLibraryStore.add(LibraryMovie(documentUri, "Original", sha256 = "same"))
        mediaLibraryStore.setSelectedGrant(mediaUri)
        mediaLibraryStore.add(LibraryMovie(mediaUri, "", sha256 = "same", accessLost = true))
        val kept = mediaLibraryStore.movies.value.single()
        assertEquals(documentUri, kept.uri)
        assertEquals("Original", kept.name)
        assertFalse(kept.accessLost)
    }

    @Test
    fun `verified selected document wins even when MediaStore has the same hash`() = runBlocking {
        mediaLibraryStore.add(LibraryMovie(mediaUri, "Original", sha256 = "same"))
        mediaLibraryStore.setSelectedGrant(documentUri)
        mediaLibraryStore.takeReadGrant(Uri.parse(documentUri))
        mediaLibraryStore.add(LibraryMovie(documentUri, "Picked", sha256 = "same"))
        assertEquals(documentUri, mediaLibraryStore.movies.value.single().uri)
    }

    @Test
    fun corruptLibrarySurvivesUntilExplicitRetry() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
        mediaLibraryStore.resetForTests()
        prefs.edit().putString("movies_json", "{broken").commit()
        mediaLibraryStore.initAsync(context)
        assertFalse(mediaLibraryStore.awaitReady())
        mediaLibraryStore.add(LibraryMovie(mediaUri, "ignored"))
        assertTrue(mediaLibraryStore.movies.value.isEmpty())
        assertEquals("{broken", prefs.getString("movies_json", null))
        prefs.edit().putString("movies_json", """[{"uri":"$documentUri","name":"A"}]""").commit()
        mediaLibraryStore.retryLoad()
        assertTrue(mediaLibraryStore.awaitReady())
        assertEquals(documentUri, mediaLibraryStore.movies.value.single().uri)
    }

    @Test
    fun inaccessibleCopyLosesToVerifiedDocument() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
        mediaLibraryStore.add(LibraryMovie(mediaUri, "A", sha256 = "same", accessLost = true))
        mediaLibraryStore.setSelectedGrant(documentUri)
        mediaLibraryStore.takeReadGrant(Uri.parse(documentUri))
        mediaLibraryStore.add(LibraryMovie(documentUri, "B", sha256 = "same"))
        mediaLibraryStore.setSelectedGrant("content://other/C")
        assertEquals(documentUri, mediaLibraryStore.movies.value.single().uri)
        withTimeout(5_000) {
            while (prefs.getString("movies_json", null)?.contains(documentUri) != true) delay(10)
        }
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)
        assertEquals(documentUri, mediaLibraryStore.movies.value.single().uri)
        assertTrue(mediaLibraryStore.hasPersistedAccess(documentUri))
    }

    @Test
    fun failedLibraryWriteRetainsGrantUntilNextCommit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val uri = Uri.parse(documentUri)
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val prefs = context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
        val failure = kotlinx.coroutines.CompletableDeferred<Unit>()
        val writes = object : SharedPreferences by prefs {
            override fun edit(): SharedPreferences.Editor {
                val delegate = prefs.edit()
                return object : SharedPreferences.Editor by delegate {
                    override fun commit(): Boolean {
                        if (prefs.contains("movies_json") && failure.complete(Unit)) return false
                        return delegate.commit()
                    }
                }
            }
        }
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = writes
            },
        )
        mediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "fixture.mp4"))
        withTimeout(5_000) {
            while (!prefs.contains("movies_json")) delay(10)
        }
        mediaLibraryStore.remove(uri)
        withTimeout(5_000) { failure.await() }
        assertTrue(mediaLibraryStore.hasPersistedAccess(documentUri))
        withTimeout(5_000) {
            while (!mediaLibraryStore.saveFailed.value) delay(10)
        }
        mediaLibraryStore.retryLoad()
        awaitGrantRelease()
        assertFalse(mediaLibraryStore.saveFailed.value)
    }

    @Before
    fun setUp() {
        mediaLibraryStore.resetForTests()
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
            .edit().clear().commit()
        mediaLibraryStore.init(context)
    }

    @After
    fun tearDown() {
        mediaLibraryStore.resetForTests()
    }

    @Test
    fun `scan fallback preserves a real name but a real rename wins`() {
        val original = LibraryMovie("content://media/external/video/media/7", "Clip")
        mediaLibraryStore.add(original)
        mediaLibraryStore.add(original.copy(name = "Video", fallbackName = true))
        assertEquals("Clip", mediaLibraryStore.movies.value.single().name)
        mediaLibraryStore.add(original.copy(name = "Video"))
        assertEquals("Video", mediaLibraryStore.movies.value.single().name)
    }

    @Test
    fun `same file via two uris becomes one record`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "big_test.mp4", sizeBytes = 157_286_400L, sha256 = "same"),
        )
        mediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "big_test.mp4", sizeBytes = 157_286_400L, sha256 = "same"),
        )

        val movies = mediaLibraryStore.movies.value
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
        mediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "fixture.mp4", sha256 = "same"))
        mediaLibraryStore.setSelectedGrant(documentUri)

        mediaLibraryStore.add(LibraryMovie(uri = mediaUri, name = "fixture.mp4", sha256 = "same"))
        assertEquals(mediaUri, mediaLibraryStore.movies.value.single().uri)
        assertTrue(mediaLibraryStore.hasPersistedAccess(documentUri))

        mediaLibraryStore.setSelectedGrant(mediaUri)
        awaitGrantRelease()
    }

    @Test
    fun `evicted document is retained if it is selected again during a picker probe`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.contentResolver.takePersistableUriPermission(Uri.parse(documentUri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        mediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "fixture.mp4", addedAt = 1))
        mediaLibraryStore.setSelectedGrant(documentUri)

        val replacements = (1..100).map {
            LibraryMovie(uri = "content://media/external/video/media/$it", name = "$it.mp4", addedAt = 2)
        }
        mediaLibraryStore.addAll(replacements)
        assertTrue(mediaLibraryStore.movies.value.none { it.uri == documentUri })
        assertTrue(mediaLibraryStore.hasPersistedAccess(documentUri))

        mediaLibraryStore.retainProbeGrant(documentUri)
        mediaLibraryStore.setSelectedGrant(mediaUri)
        mediaLibraryStore.setSelectedGrant(documentUri)
        mediaLibraryStore.releaseProbeGrant(documentUri)
        assertTrue(mediaLibraryStore.hasPersistedAccess(documentUri))

        mediaLibraryStore.setSelectedGrant(null)
        awaitGrantRelease()
    }

    @Test
    fun `different files with same name and size stay separate across scans`() {
        repeat(3) {
            mediaLibraryStore.addAll(
                listOf(
                    LibraryMovie(uri = mediaUri, name = "test.mp4", sizeBytes = 1_000_000L),
                    LibraryMovie(uri = documentUri, name = "test.mp4", sizeBytes = 1_000_000L),
                ),
            )
        }

        assertEquals(2, mediaLibraryStore.movies.value.size)
        assertEquals(setOf(mediaUri, documentUri), mediaLibraryStore.movies.value.map { it.uri }.toSet())
    }

    @Test
    fun `sha256 wins over different name`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "old_name.mp4", sizeBytes = 5L, sha256 = "abc"),
        )
        mediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "new_name.mp4", sizeBytes = 5L, sha256 = "abc"),
        )

        val movie = mediaLibraryStore.movies.value.single()
        assertEquals("new_name.mp4", movie.name)
        assertEquals("abc", movie.sha256)
    }

    @Test
    fun `different sha256 keeps records apart`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "film.mp4", sizeBytes = 10L, sha256 = "aaa"),
        )
        mediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "film.mp4", sizeBytes = 10L, sha256 = "bbb"),
        )

        assertEquals(2, mediaLibraryStore.movies.value.size)
    }

    @Test
    fun `different size keeps records apart`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "film.mp4", sizeBytes = 10L),
        )
        mediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "film.mp4", sizeBytes = 20L),
        )

        assertEquals(2, mediaLibraryStore.movies.value.size)
    }

    @Test
    fun `same name and size without hashes is not proof of duplicate`() {
        mediaLibraryStore.add(LibraryMovie(uri = mediaUri, name = "film.mp4", sizeBytes = 10L))
        mediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "film.mp4", sizeBytes = 10L))

        assertEquals(2, mediaLibraryStore.movies.value.size)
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
        mediaLibraryStore.addAll(
            staleEntries.map { uri -> LibraryMovie(uri = uri, name = "deleted.mp4") },
        )
        val newlyFound = LibraryMovie(
            uri = "content://media/external/video/media/200",
            name = "new.mp4",
            addedAt = Long.MAX_VALUE,
        )

        val stale = MediaStoreScanner.staleMediaStoreUris(
            existing = mediaLibraryStore.movies.value.map { it.uri },
            found = listOf(newlyFound.uri),
            scanComplete = true,
        )
        mediaLibraryStore.reconcileScan(listOf(newlyFound), stale.toSet())

        assertEquals(listOf(newlyFound), mediaLibraryStore.movies.value)
    }

    @Test
    fun `provider failure preserves full library and successful retry refreshes it`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider = registerMediaProvider(context).apply { externalMovieId = 101L }
        mediaLibraryStore.addAll(
            (1L..100L).map { id ->
                LibraryMovie("${Media.EXTERNAL_CONTENT_URI}/$id", "stored.mp4", addedAt = 1, lastPlayedAt = id)
            },
        )
        val stored = mediaLibraryStore.movies.value
        val foundUri = "${Media.EXTERNAL_CONTENT_URI}/101"
        // The external query succeeds before the internal provider returns no cursor.
        assertEquals(MediaStoreScanner.RefreshResult.FAILED, MediaStoreScanner.refreshLibrary(context) { true })
        assertEquals(stored, mediaLibraryStore.movies.value)

        provider.internalAvailable = true
        assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context) { true })
        assertEquals(foundUri, mediaLibraryStore.movies.value.single().uri)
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
        mediaLibraryStore.add(stored)

        assertEquals(MediaStoreScanner.RefreshResult.EMPTY, MediaStoreScanner.refreshLibrary(context) { fullAccess })
        assertTrue(fullAccess)
        assertEquals(listOf(stored), mediaLibraryStore.movies.value)

        assertEquals(MediaStoreScanner.RefreshResult.EMPTY, MediaStoreScanner.refreshLibrary(context) { fullAccess })
        assertTrue(mediaLibraryStore.movies.value.isEmpty())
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
        mediaLibraryStore.add(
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
        mediaLibraryStore.add(
            LibraryMovie(
                uri = documentUri,
                name = "other.mp4",
                sizeBytes = 100L,
                sha256 = "other".repeat(12) + "abcd",
                contentRevision = "d:1|g:1|s:100",
            ),
        )
        assertEquals(2, mediaLibraryStore.movies.value.size)

        mediaLibraryStore.reconcileScan(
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
        val movies = mediaLibraryStore.movies.value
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
        mediaLibraryStore.add(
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
        mediaLibraryStore.reconcileScan(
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
        val movie = mediaLibraryStore.movies.value.single()
        assertEquals(sha, movie.sha256)
        assertEquals(100L, movie.addedAt)
        assertEquals(150L, movie.lastPlayedAt)
    }

    @Test
    fun `discarding a cached hash preserves library ordering metadata`() {
        mediaLibraryStore.add(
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

        mediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "film.mp4",
            info = MediaInfo(name = "film.mp4", sizeBytes = 100L, sha256 = null),
            discardCachedHash = true,
            contentRevision = "d:1|g:1|s:100",
        )

        val movie = mediaLibraryStore.movies.value.single()
        assertNull(movie.sha256)
        assertEquals(100L, movie.addedAt)
        assertEquals(150L, movie.lastPlayedAt)
    }

    @Test
    fun `upsertInfo merges by content when uri differs`() {
        mediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "big_test.mp4",
                sizeBytes = 157_286_400L,
                sha256 = "abc",
                lastPlayedAt = 42L,
            ),
        )

        mediaLibraryStore.upsertInfo(
            Uri.parse(documentUri),
            name = "big_test.mp4",
            info = MediaInfo(sizeBytes = 157_286_400L, durationMs = 123_000L, sha256 = "abc"),
        )

        val movie = mediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, movie.uri)
        assertEquals(123_000L, movie.durationMs)
        assertEquals("abc", movie.sha256)
        assertEquals(42L, movie.lastPlayedAt)
    }

    @Test
    fun `merged duplicate keeps retained uri revision and hash across rescan`() {
        val sha = "c".repeat(64)
        mediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = sha,
                contentRevision = "media:1",
            ),
        )
        mediaLibraryStore.add(
            LibraryMovie(
                uri = documentUri,
                name = "film.mp4",
                sizeBytes = 100L,
                sha256 = sha,
                contentRevision = "document:9",
            ),
        )
        val merged = mediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, merged.uri)
        assertEquals("media:1", merged.contentRevision)
        assertEquals(sha, merged.sha256)

        mediaLibraryStore.reconcileScan(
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
        val scanned = mediaLibraryStore.movies.value.single()
        assertEquals(sha, scanned.sha256)
        assertEquals("media:1", scanned.contentRevision)
    }

    @Test
    fun `upsertInfo keeps good name when probe failed`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "Good name.mp4", sizeBytes = 10L),
        )

        mediaLibraryStore.upsertInfo(Uri.parse(mediaUri), name = null, info = null)

        assertEquals("Good name.mp4", mediaLibraryStore.movies.value.single().name)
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
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)

        assertEquals(2, mediaLibraryStore.movies.value.size)
        assertEquals(setOf(mediaUri, documentUri), mediaLibraryStore.movies.value.map { it.uri }.toSet())
    }

    @Test
    fun `markPlayed and remove work by uri`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "test.mp4", sizeBytes = 1000L),
        )

        mediaLibraryStore.markPlayed(Uri.parse(mediaUri), atMillis = 777L)
        assertEquals(777L, mediaLibraryStore.movies.value.single().lastPlayedAt)

        mediaLibraryStore.remove(Uri.parse(mediaUri))
        assertTrue(mediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `record without metadata is keyed by uri`() {
        val movie = LibraryMovie(uri = mediaUri, name = "unknown.mp4")
        assertEquals("uri:$mediaUri", mediaLibraryStore.identityOf(movie))
        assertTrue(mediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `broken json in prefs does not crash init`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Битые данные в SharedPreferences: init обязан пережить их через
        // runCatching и открыть пустую библиотеку, а не упасть.
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
            .edit().putString("movies_json", "{ это не JSON [").commit()
        mediaLibraryStore.resetForTests()

        mediaLibraryStore.init(context)

        assertTrue(mediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `library never grows past max items`() {
        // 101 уникальная запись: без метаданных ключ — URI, слиться не с чем,
        // поэтому список упирается в MAX_ITEMS (100), а не в дедупликацию.
        repeat(101) { index ->
            mediaLibraryStore.add(
                LibraryMovie(
                    uri = "content://media/external/video/media/$index",
                    name = "movie_$index.mp4",
                ),
            )
        }

        assertEquals(100, mediaLibraryStore.movies.value.size)
        // Лимит не «съедает» повторы: каждая запись уникальна.
        assertEquals(100, mediaLibraryStore.movies.value.map { it.uri }.distinct().size)
    }

    @Test
    fun `repeated upsert keeps one record and stable order`() {
        mediaLibraryStore.add(
            LibraryMovie(uri = mediaUri, name = "first.mp4", sizeBytes = 10L, addedAt = 1_000L),
        )
        mediaLibraryStore.add(
            LibraryMovie(uri = documentUri, name = "second.mp4", sizeBytes = 20L, addedAt = 2_000L),
        )

        repeat(3) {
            mediaLibraryStore.upsertInfo(
                Uri.parse(mediaUri),
                name = "first.mp4",
                info = MediaInfo(sizeBytes = 10L, durationMs = 5_000L, sha256 = "aaa"),
            )
        }

        val movies = mediaLibraryStore.movies.value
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
