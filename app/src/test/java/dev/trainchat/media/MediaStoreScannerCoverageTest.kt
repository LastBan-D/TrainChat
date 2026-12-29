package dev.trainchat.media

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore.Video.Media
import androidx.test.core.app.ApplicationProvider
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

/** Branch coverage for MediaStore cursor decoding and refresh decisions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaStoreScannerCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var provider: ScanProvider

    @Before
    fun setUp() {
        mediaLibraryStore.resetForTests()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        mediaLibraryStore.init(context)
        provider = ScanProvider()
        val authority = checkNotNull(Media.EXTERNAL_CONTENT_URI.authority)
        provider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, provider)
    }

    @After
    fun tearDown() {
        mediaLibraryStore.resetForTests()
        provider.externalRows = emptyList()
        provider.internalRows = emptyList()
    }

    private fun row(
        id: Long,
        name: String?,
        duration: Long?,
        size: Long?,
        added: Long = 1L,
        modified: Long? = null,
        generation: Long? = null,
    ): Array<Any?> = arrayOf(id, name, duration, size, added, modified, generation)

    @Test
    fun `full refresh tracks rows past 200 and prunes missing favorites`() = runBlocking {
        provider.externalRows = (1L..205L).map { row(it, "$it.mp4", 1L, 1L) }
        val present = "${Media.EXTERNAL_CONTENT_URI}/205"
        val missing = "${Media.EXTERNAL_CONTENT_URI}/206"
        mediaLibraryStore.addAll(
            listOf(
                LibraryMovie(present, "present.mp4", addedAt = 1, lastPlayedAt = Long.MAX_VALUE),
                LibraryMovie(missing, "missing.mp4", addedAt = 2, lastPlayedAt = Long.MAX_VALUE),
            ),
        )
        assertEquals(200, MediaStoreScanner.scan(context).size)
        assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context) { true })
        val refreshed = mediaLibraryStore.movies.value
        assertTrue(refreshed.any { it.uri == present })
        assertTrue(refreshed.none { it.uri == missing })
    }

    @Test
    fun `scan decodes optional columns and revision metadata`() = runBlocking {
        provider.externalRows = listOf(
            row(1L, "good.mp4", 120_000L, 5_000L, added = 3L, modified = 10L, generation = 2L),
            row(2L, null, -1L, 0L, added = 2L, modified = -1L, generation = 0L),
            row(3L, "  ", null, null, added = 1L, modified = null, generation = null),
        )

        val scanned = MediaStoreScanner.scan(context)
        assertEquals(3, scanned.size)
        assertEquals("good.mp4", scanned[0].name)
        assertEquals(120_000L, scanned[0].durationMs)
        assertEquals(5_000L, scanned[0].sizeBytes)
        assertEquals("d:10|g:2|s:5000", scanned[0].contentRevision)
        assertEquals(context.getString(dev.trainchat.R.string.common_video_name), scanned[1].name)
        assertNull(scanned[1].durationMs)
        assertNull(scanned[1].sizeBytes)
        assertNull(scanned[1].contentRevision)
        assertEquals(context.getString(dev.trainchat.R.string.common_video_name), scanned[2].name)
    }

    @Test
    fun `scan treats null optional revision metadata as an unknown revision`() = runBlocking {
        provider.externalRows = listOf(row(9L, "legacy.mp4", 30_000L, 100L, added = 9L))
        val scanned = MediaStoreScanner.scan(context)
        assertEquals(1, scanned.size)
        val movie = scanned.single()
        assertEquals(30_000L, movie.durationMs)
        assertEquals(100L, movie.sizeBytes)
        assertNull(movie.contentRevision)
        assertEquals(9_000L, movie.addedAt)
    }

    @Test
    fun `scan limit bounds results while full refresh prunes stale media entries`() = runBlocking {
        provider.externalRows = listOf(
            row(1L, "a.mp4", 1L, 1L),
            row(2L, "b.mp4", 1L, 1L),
            row(3L, "c.mp4", 1L, 1L),
        )
        mediaLibraryStore.addAll(
            listOf(LibraryMovie("${Media.EXTERNAL_CONTENT_URI}/99", "old.mp4", addedAt = 1)),
        )

        val limited = MediaStoreScanner.scan(context, limit = 2)
        assertEquals(2, limited.size)
        assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context, { true }))
        assertEquals(3, mediaLibraryStore.movies.value.size)
        assertTrue(mediaLibraryStore.movies.value.none { it.name == "old.mp4" })
    }

    @Test
    fun `scan applies limit after merging both media collections by date`() = runBlocking {
        provider.externalRows = listOf(
            row(1L, "external-old.mp4", 1L, 1L, added = 1L),
            row(2L, "external-new.mp4", 1L, 1L, added = 4L),
        )
        provider.internalRows = listOf(
            row(3L, "internal-old.mp4", 1L, 1L, added = 2L),
            row(4L, "internal-new.mp4", 1L, 1L, added = 3L),
        )

        val scanned = MediaStoreScanner.scan(context, limit = 3)

        assertEquals(3, scanned.size)
        assertTrue(scanned.any { it.name == "external-new.mp4" })
        assertTrue(scanned.any { it.name == "internal-new.mp4" })
        assertFalse(scanned.any { it.name == "external-old.mp4" })
    }

    @Test
    fun `failed external query preserves library and successful refresh prunes stale media entries`() = runBlocking {
        val safUri = "content://com.example.documents/document/1"
        mediaLibraryStore.add(LibraryMovie("${Media.EXTERNAL_CONTENT_URI}/99", "stale.mp4", addedAt = 1))
        mediaLibraryStore.add(LibraryMovie(safUri, "kept.mp4", addedAt = 2))
        provider.failExternal = true

        assertEquals(MediaStoreScanner.RefreshResult.FAILED, MediaStoreScanner.refreshLibrary(context, { true }))
        assertEquals(2, mediaLibraryStore.movies.value.size)

        provider.failExternal = false
        provider.externalRows = listOf(row(5L, "fresh.mp4", 1_000L, 20L))
        assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context, { true }))
        assertEquals(
            setOf("${Media.EXTERNAL_CONTENT_URI}/5", safUri),
            mediaLibraryStore.movies.value.map { it.uri }.toSet(),
        )
    }

    @Test
    fun `resolveMovieName falls back for blank provider names`() {
        val fallback = context.getString(dev.trainchat.R.string.common_video_name)
        assertEquals(fallback, MediaStoreScanner.resolveMovieName(context, null))
        assertEquals(fallback, MediaStoreScanner.resolveMovieName(context, "   "))
        assertEquals("Real.mp4", MediaStoreScanner.resolveMovieName(context, "Real.mp4"))
    }

    private class ScanProvider : ContentProvider() {
        var columnNames: Array<String> = arrayOf(
            Media._ID,
            Media.DISPLAY_NAME,
            Media.DURATION,
            Media.SIZE,
            Media.DATE_ADDED,
            Media.DATE_MODIFIED,
            Media.GENERATION_MODIFIED,
        )
        var externalRows: List<Array<Any?>> = emptyList()
        var internalRows: List<Array<Any?>> = emptyList()
        var failExternal = false

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): MatrixCursor? {
            if (uri == Media.EXTERNAL_CONTENT_URI && failExternal) return null
            val rows = if (uri == Media.EXTERNAL_CONTENT_URI) externalRows else internalRows
            return MatrixCursor(columnNames).apply { rows.forEach { addRow(it) } }
        }
    }
}
