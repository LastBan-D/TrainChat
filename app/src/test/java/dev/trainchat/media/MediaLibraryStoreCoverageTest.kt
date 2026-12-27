package dev.trainchat.media

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.proto.MediaInfo
import java.util.concurrent.ConcurrentLinkedQueue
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

/** Branch coverage for persisted grants, identity resolution and library merging. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaLibraryStoreCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val mediaUri = "content://media/external/video/media/11"
    private val docUri = "content://com.example.documents/document/11"
    private val otherDocUri = "content://com.example.documents/document/22"

    @Before
    fun setUp() {
        mediaLibraryStore.resetForTests()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        mediaLibraryStore.init(context)
    }

    @After
    fun tearDown() {
        mediaLibraryStore.resetForTests()
    }

    private fun grant(uri: String) {
        context.contentResolver.takePersistableUriPermission(
            Uri.parse(uri),
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
    }

    @Test
    fun `SAF grant read take and release all run off the main thread`() = runBlocking {
        val callerIsMain = ConcurrentLinkedQueue<Boolean>()
        val observed = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getContentResolver(): ContentResolver {
                callerIsMain.add(Looper.myLooper() == Looper.getMainLooper())
                return super.getContentResolver()
            }
        }
        val uri = Uri.parse(docUri)
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(observed)
        mediaLibraryStore.setSelectedGrant(docUri)
        mediaLibraryStore.takeReadGrant(uri)
        assertTrue(mediaLibraryStore.hasPersistedAccess(docUri))

        mediaLibraryStore.setSelectedGrant(null)
        assertFalse(mediaLibraryStore.hasPersistedAccess(docUri))
        assertTrue("expected read, take and release calls", callerIsMain.size >= 3)
        assertFalse("a SAF operation used the main looper", callerIsMain.contains(true))
    }

    @Test
    fun `persisted access is assumed for media and uninitialized store but checked for saf`() = runBlocking {
        assertTrue(mediaLibraryStore.hasPersistedAccess(mediaUri))
        assertTrue(mediaLibraryStore.hasPersistedAccess("file:///movie.mp4"))
        assertFalse(mediaLibraryStore.hasPersistedAccess(docUri))
        grant(docUri)
        assertTrue(mediaLibraryStore.hasPersistedAccess(docUri))

        mediaLibraryStore.resetForTests()
        assertTrue("uninitialized store does not revoke access", mediaLibraryStore.hasPersistedAccess(docUri))
    }

    @Test
    fun `refreshAccessState tracks grant loss and restoration for saf entries`() = runBlocking {
        mediaLibraryStore.add(LibraryMovie(docUri, "Doc", addedAt = 1))
        mediaLibraryStore.add(LibraryMovie(mediaUri, "Media", addedAt = 2))
        grant(docUri)
        mediaLibraryStore.refreshAccessState()
        assertFalse(mediaLibraryStore.movies.value.first { it.uri == docUri }.accessLost)

        context.contentResolver.releasePersistableUriPermission(
            Uri.parse(docUri),
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
        mediaLibraryStore.refreshAccessState()
        assertTrue(mediaLibraryStore.movies.value.first { it.uri == docUri }.accessLost)
        assertFalse(mediaLibraryStore.movies.value.first { it.uri == mediaUri }.accessLost)
        mediaLibraryStore.refreshAccessState()

        grant(docUri)
        mediaLibraryStore.refreshAccessState()
        assertFalse(mediaLibraryStore.movies.value.first { it.uri == docUri }.accessLost)
    }

    @Test
    fun `markAccessLost ignores unknown and already lost entries`() {
        mediaLibraryStore.add(LibraryMovie(docUri, "Doc", addedAt = 1))
        mediaLibraryStore.markAccessLost(null)
        mediaLibraryStore.markAccessLost(otherDocUri)
        assertFalse(mediaLibraryStore.movies.value.single().accessLost)

        mediaLibraryStore.markAccessLost(docUri)
        assertTrue(mediaLibraryStore.movies.value.single().accessLost)
        mediaLibraryStore.markAccessLost(docUri)
        assertTrue(mediaLibraryStore.movies.value.single().accessLost)
    }

    @Test
    fun `releaseUnownedGrant only releases after selection and probe grants end`() = runBlocking {
        grant(docUri)
        mediaLibraryStore.setSelectedGrant(docUri)
        assertTrue(mediaLibraryStore.hasPersistedAccess(docUri))

        mediaLibraryStore.retainProbeGrant(docUri)
        mediaLibraryStore.retainProbeGrant(docUri)
        mediaLibraryStore.setSelectedGrant(null)
        mediaLibraryStore.releaseProbeGrant(docUri)
        assertTrue("one probe still holds the grant", mediaLibraryStore.hasPersistedAccess(docUri))
        mediaLibraryStore.releaseProbeGrant(docUri)
        assertFalse("unowned SAF grant is released", mediaLibraryStore.hasPersistedAccess(docUri))
        mediaLibraryStore.releaseProbeGrant(docUri)
        assertFalse(mediaLibraryStore.hasPersistedAccess(docUri))
    }

    @Test
    fun `upsertInfo falls back to path segment or default label for nameless entries`() {
        mediaLibraryStore.upsertInfo(Uri.parse("content://media/external/video/media/77"), null, null)
        assertEquals("77", mediaLibraryStore.movies.value.single().name)
        assertEquals("uri:$mediaUri", mediaLibraryStore.identityOf(LibraryMovie(mediaUri, "x")))

        mediaLibraryStore.upsertInfo(Uri.parse(docUri), null, null)
        assertEquals("11", mediaLibraryStore.movies.value.first { it.uri == docUri }.name)
    }

    @Test
    fun `identityOf normalizes sha and falls back to uri when blank`() {
        assertEquals("sha:abcdef", mediaLibraryStore.identityOf(LibraryMovie(mediaUri, "a", sha256 = "  ABCDEF ")))
        assertEquals("uri:$mediaUri", mediaLibraryStore.identityOf(LibraryMovie(mediaUri, "a", sha256 = "   ")))
        assertNull(mediaLibraryStore.movies.value.firstOrNull())
    }

    @Test
    fun `upsertInfo discards cached hash on revision change and keeps it on same revision`() {
        mediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "A",
                sizeBytes = 100,
                durationMs = 5_000,
                addedAt = 10,
                lastPlayedAt = 20,
                sha256 = "cached",
                contentRevision = "rev-1",
            ),
        )
        mediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "A",
            info = MediaInfo(sizeBytes = 100, durationMs = 5_000, sha256 = null),
            contentRevision = "rev-1",
        )
        assertEquals("cached", mediaLibraryStore.movies.value.single().sha256)

        mediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "A",
            info = MediaInfo(sizeBytes = 100, durationMs = 5_000, sha256 = "new-sha"),
            contentRevision = "rev-2",
        )
        val movie = mediaLibraryStore.movies.value.single()
        assertEquals("new-sha", movie.sha256)
        assertEquals("rev-2", movie.contentRevision)
        assertEquals(10L, movie.addedAt)
        assertEquals(20L, movie.lastPlayedAt)
    }

    @Test
    fun `upsertInfo inherits good name from another uri with the same sha`() {
        mediaLibraryStore.add(LibraryMovie(mediaUri, "Good name.mp4", sizeBytes = 100, sha256 = "same-sha"))
        mediaLibraryStore.upsertInfo(
            Uri.parse(docUri),
            name = null,
            info = MediaInfo(sizeBytes = 100, sha256 = "SAME-SHA"),
        )
        val movie = mediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, movie.uri)
        assertEquals("Good name.mp4", movie.name)
    }

    @Test
    fun `size revision and unknown metadata duration changes invalidate cached hash`() {
        mediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "A",
                sizeBytes = 100,
                durationMs = 5_000,
                sha256 = "old",
                contentRevision = "rev-1",
            ),
        )
        mediaLibraryStore.addAll(
            listOf(LibraryMovie(mediaUri, "A", sizeBytes = 200, durationMs = 5_000, contentRevision = "rev-1")),
        )
        assertNull("size change must clear hash", mediaLibraryStore.movies.value.single().sha256)

        mediaLibraryStore.add(LibraryMovie(otherDocUri, "B", sizeBytes = 100, durationMs = 5_000, sha256 = "b-sha"))
        mediaLibraryStore.addAll(
            listOf(LibraryMovie(otherDocUri, "B", sizeBytes = 100, durationMs = 7_000, contentRevision = null)),
        )
        assertNull(
            "duration change without revision must clear hash",
            mediaLibraryStore.movies.value.first { it.uri == otherDocUri }.sha256,
        )

        mediaLibraryStore.add(
            LibraryMovie(docUri, "C", sizeBytes = 100, durationMs = 5_000, sha256 = "c-sha", contentRevision = "rev-c"),
        )
        mediaLibraryStore.addAll(
            listOf(LibraryMovie(docUri, "C", sizeBytes = 100, durationMs = 7_000, contentRevision = "rev-c")),
        )
        assertEquals(
            "known revision keeps hash on duration change",
            "c-sha",
            mediaLibraryStore.movies.value.first { it.uri == docUri }.sha256,
        )
    }

    @Test
    fun `merging by sha prefers media store uri and preserves timestamps`() {
        mediaLibraryStore.add(
            LibraryMovie(docUri, "Doc", sizeBytes = 100, addedAt = 50, lastPlayedAt = 70, sha256 = "same"),
        )
        mediaLibraryStore.add(
            LibraryMovie(mediaUri, "Media", sizeBytes = 100, addedAt = 10, sha256 = "same"),
        )
        val merged = mediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, merged.uri)
        assertEquals("Media", merged.name)
        assertEquals(10L, merged.addedAt)
        assertEquals(70L, merged.lastPlayedAt)
        assertEquals("same", merged.sha256)
    }

    @Test
    fun `merging by sha prefers media store uri and its revision`() {
        mediaLibraryStore.add(LibraryMovie(docUri, "Doc", sha256 = "same", contentRevision = "rev-doc"))
        mediaLibraryStore.add(LibraryMovie(mediaUri, "Media", sha256 = "same", contentRevision = "rev-media"))
        val merged = mediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, merged.uri)
        assertEquals("rev-media", merged.contentRevision)
        assertEquals("same", merged.sha256)
    }

    @Test
    fun `addAll and markPlayed ignore empty updates and keep ordering`() {
        mediaLibraryStore.addAll(emptyList())
        assertTrue(mediaLibraryStore.movies.value.isEmpty())
        mediaLibraryStore.add(LibraryMovie(mediaUri, "A", addedAt = 10))
        mediaLibraryStore.add(LibraryMovie(docUri, "B", addedAt = 20))
        mediaLibraryStore.markPlayed(Uri.parse(mediaUri), atMillis = 100L)
        assertEquals(mediaUri, mediaLibraryStore.movies.value.first().uri)
        mediaLibraryStore.remove(Uri.parse(otherDocUri))
        assertEquals(2, mediaLibraryStore.movies.value.size)
    }
}
