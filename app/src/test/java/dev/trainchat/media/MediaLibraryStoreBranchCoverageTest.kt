package dev.trainchat.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for preference loading, info merging and content-change rules. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaLibraryStoreBranchCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val mediaUri = "content://media/external/video/media/11"
    private val docUri = "content://com.example.documents/document/11"
    private val otherMediaUri = "content://media/external/video/media/22"
    private val otherDocUri = "content://com.example.documents/document/22"

    @Before
    fun setUp() {
        MediaLibraryStore.resetForTests()
        prefs.edit().clear().commit()
        MediaLibraryStore.init(context)
    }

    @After
    fun tearDown() {
        MediaLibraryStore.resetForTests()
    }

    private fun grant(uri: String) {
        context.contentResolver.takePersistableUriPermission(
            Uri.parse(uri),
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
    }

    @Test
    fun `init is idempotent and refresh before initialization is a no-op`() = runBlocking {
        MediaLibraryStore.add(LibraryMovie(mediaUri, "Movie", addedAt = 1))
        assertTrue(MediaLibraryStore.loaded.value)

        MediaLibraryStore.init(context)

        assertTrue(MediaLibraryStore.loaded.value)
        assertEquals(listOf("Movie"), MediaLibraryStore.movies.value.map { it.name })

        MediaLibraryStore.resetForTests()
        MediaLibraryStore.refreshAccessState()
        assertFalse(MediaLibraryStore.loaded.value)
        assertTrue(MediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `stored preferences are ordered capped and persisted back on init`() {
        MediaLibraryStore.resetForTests()
        val stored = (0 until 101).map { index ->
            LibraryMovie(
                uri = "content://media/external/video/media/$index",
                name = "Movie $index",
                addedAt = index.toLong(),
                lastPlayedAt = if (index == 0) 500L else null,
            )
        }
        prefs.edit().putString("movies_json", json.encodeToString(stored)).commit()

        MediaLibraryStore.init(context)

        assertTrue(MediaLibraryStore.loaded.value)
        val loaded = MediaLibraryStore.movies.value
        assertEquals(100, loaded.size)
        assertEquals("content://media/external/video/media/0", loaded.first().uri)
        assertFalse(loaded.any { it.uri == "content://media/external/video/media/1" })
    }

    @Test
    fun `invalid stored json yields an empty initialized library`() {
        MediaLibraryStore.resetForTests()
        prefs.edit().putString("movies_json", "{not-json").commit()

        MediaLibraryStore.init(context)

        assertTrue(MediaLibraryStore.loaded.value)
        assertTrue(MediaLibraryStore.movies.value.isEmpty())
    }

    @Test
    fun `upsertInfo applies discard rules blank names and timestamp fallbacks`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "Old name",
                durationMs = 5_000L,
                sizeBytes = 100L,
                addedAt = 10L,
                lastPlayedAt = 20L,
                sha256 = "old",
                contentRevision = "rev-1",
            ),
        )

        MediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "   ",
            info = MediaInfo(sizeBytes = 200L, durationMs = 6_000L, sha256 = "new"),
            discardCachedHash = true,
            contentRevision = "rev-1",
        )
        val updated = MediaLibraryStore.movies.value.single()
        assertEquals("Old name", updated.name)
        assertEquals(200L, updated.sizeBytes)
        assertEquals(6_000L, updated.durationMs)
        assertEquals("new", updated.sha256)
        assertEquals(10L, updated.addedAt)
        assertEquals(20L, updated.lastPlayedAt)
        assertEquals("rev-1", updated.contentRevision)

        MediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = null,
            info = null,
            discardCachedHash = true,
        )
        val discarded = MediaLibraryStore.movies.value.single()
        assertNull("discardCachedHash must drop the cached hash", discarded.sha256)
        assertEquals("Old name", discarded.name)
        assertEquals(200L, discarded.sizeBytes)
        assertEquals(6_000L, discarded.durationMs)
        assertEquals(10L, discarded.addedAt)
        assertEquals(20L, discarded.lastPlayedAt)

        MediaLibraryStore.upsertInfo(Uri.parse(otherMediaUri), name = " ", info = null)
        val pathNamed = MediaLibraryStore.movies.value.first { it.uri == otherMediaUri }
        assertEquals("22", pathNamed.name)
        assertTrue(pathNamed.addedAt > 0L)

        MediaLibraryStore.upsertInfo(Uri.parse("content:"), name = null, info = null)
        val defaultNamed = MediaLibraryStore.movies.value.first { it.uri == "content:" }
        assertEquals(context.getString(dev.trainchat.R.string.common_video_name), defaultNamed.name)

        MediaLibraryStore.addAll(listOf(LibraryMovie(docUri, "No time", addedAt = 0L)))
        MediaLibraryStore.upsertInfo(Uri.parse(docUri), name = "No time", info = null)
        val refreshedTime = MediaLibraryStore.movies.value.first { it.uri == docUri }
        assertTrue("zero addedAt must be replaced with current time", refreshedTime.addedAt > 0L)
    }

    @Test
    fun `upsertInfo revision change clears hash and tracks SAF access state`() = runBlocking {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = docUri,
                name = "Doc",
                addedAt = 1L,
                sha256 = "cached",
                contentRevision = "rev-1",
                accessLost = true,
            ),
        )

        MediaLibraryStore.upsertInfo(
            Uri.parse(docUri),
            name = "Doc",
            info = MediaInfo(sha256 = null),
            contentRevision = "rev-2",
        )
        val changed = MediaLibraryStore.movies.value.single()
        assertNull("revision change must discard cached hash", changed.sha256)
        assertEquals("rev-2", changed.contentRevision)
        assertTrue("lost SAF access stays lost while no grant exists", changed.accessLost)

        grant(docUri)
        MediaLibraryStore.refreshAccessState()
        MediaLibraryStore.upsertInfo(
            Uri.parse(docUri),
            name = "Doc 2",
            info = null,
            discardCachedHash = true,
            contentRevision = "rev-2",
        )
        val restored = MediaLibraryStore.movies.value.single()
        assertFalse(restored.accessLost)
        assertEquals("Doc 2", restored.name)

        MediaLibraryStore.upsertInfo(Uri.parse(otherDocUri), name = "Other", info = MediaInfo(sha256 = "s"))
        val newSaf = MediaLibraryStore.movies.value.first { it.uri == otherDocUri }
        assertFalse("a new SAF entry without prior loss is not marked lost", newSaf.accessLost)
    }

    @Test
    fun `normalized sha merges entries and preserves metadata rules`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = docUri,
                name = "Doc",
                sizeBytes = 100L,
                durationMs = 5_000L,
                addedAt = 50L,
                lastPlayedAt = null,
                sha256 = "abc",
                contentRevision = "rev-doc",
                accessLost = true,
            ),
        )

        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = mediaUri,
                    name = "   ",
                    sizeBytes = null,
                    durationMs = 9_000L,
                    addedAt = 0L,
                    lastPlayedAt = 70L,
                    sha256 = " ABC ",
                    contentRevision = "rev-media",
                    accessLost = false,
                ),
            ),
        )
        val merged = MediaLibraryStore.movies.value.single()
        assertEquals(mediaUri, merged.uri)
        assertEquals("Doc", merged.name)
        assertEquals("abc", merged.sha256)
        assertEquals(50L, merged.addedAt)
        assertEquals(70L, merged.lastPlayedAt)
        assertEquals(100L, merged.sizeBytes)
        assertEquals(9_000L, merged.durationMs)
        assertEquals("rev-media", merged.contentRevision)
        assertFalse(merged.accessLost)

        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = mediaUri,
                    name = "New name",
                    sizeBytes = 100L,
                    durationMs = 9_000L,
                    addedAt = 0L,
                    lastPlayedAt = null,
                    sha256 = null,
                    contentRevision = "rev-media",
                    accessLost = false,
                ),
            ),
        )
        val keptHash = MediaLibraryStore.movies.value.single()
        assertEquals("New name", keptHash.name)
        assertEquals("abc", keptHash.sha256)
        assertEquals(50L, keptHash.addedAt)
        assertEquals(70L, keptHash.lastPlayedAt)

        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = otherDocUri,
                    name = "B",
                    sizeBytes = 100L,
                    durationMs = 5_000L,
                    addedAt = 7L,
                    sha256 = null,
                ),
            ),
        )
        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = otherDocUri,
                    name = "B2",
                    sizeBytes = 100L,
                    durationMs = 5_000L,
                    addedAt = 9L,
                    sha256 = " NEW ",
                ),
            ),
        )
        val learnedHash = MediaLibraryStore.movies.value.first { it.uri == otherDocUri }
        assertEquals("new", learnedHash.sha256)
        assertEquals("B2", learnedHash.name)
        assertEquals(7L, learnedHash.addedAt)
    }

    @Test
    fun `two saf uris with equal sha prefer the older uri and its revision`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = docUri,
                name = "Old",
                sha256 = "same",
                contentRevision = "rev-old",
                addedAt = 5L,
                lastPlayedAt = null,
            ),
        )
        MediaLibraryStore.add(
            LibraryMovie(
                uri = otherDocUri,
                name = "New",
                sha256 = "same",
                contentRevision = "rev-other",
                addedAt = 3L,
                lastPlayedAt = 8L,
                sizeBytes = 20L,
            ),
        )

        val merged = MediaLibraryStore.movies.value.single()
        assertEquals(docUri, merged.uri)
        assertEquals("New", merged.name)
        assertEquals("same", merged.sha256)
        assertEquals("rev-old", merged.contentRevision)
        assertEquals(3L, merged.addedAt)
        assertEquals(8L, merged.lastPlayedAt)
        assertEquals(20L, merged.sizeBytes)
    }

    @Test
    fun `contentChanged rules clear hash only for revision size or unknown-duration changes`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "A",
                sizeBytes = 100L,
                durationMs = 5_000L,
                sha256 = "old",
                contentRevision = "rev-1",
            ),
        )
        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = mediaUri,
                    name = "A",
                    sizeBytes = null,
                    durationMs = 7_000L,
                    sha256 = null,
                    contentRevision = "rev-1",
                ),
            ),
        )
        val knownRevision = MediaLibraryStore.movies.value.single()
        assertEquals("old", knownRevision.sha256)
        assertEquals(100L, knownRevision.sizeBytes)
        assertEquals(7_000L, knownRevision.durationMs)

        MediaLibraryStore.add(
            LibraryMovie(
                uri = otherDocUri,
                name = "B",
                sizeBytes = 100L,
                durationMs = 5_000L,
                sha256 = "old-b",
                contentRevision = null,
            ),
        )
        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = otherDocUri,
                    name = "B",
                    sizeBytes = null,
                    durationMs = 7_000L,
                    sha256 = null,
                    contentRevision = null,
                ),
            ),
        )
        val unknownRevision = MediaLibraryStore.movies.value.first { it.uri == otherDocUri }
        assertNull(unknownRevision.sha256)
        assertEquals(100L, unknownRevision.sizeBytes)
        assertEquals(7_000L, unknownRevision.durationMs)

        MediaLibraryStore.add(
            LibraryMovie(
                uri = docUri,
                name = "C",
                sizeBytes = 100L,
                durationMs = 5_000L,
                sha256 = "old-c",
                contentRevision = "rev-a",
            ),
        )
        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = docUri,
                    name = "C",
                    sizeBytes = 100L,
                    durationMs = 5_000L,
                    sha256 = null,
                    contentRevision = "rev-b",
                ),
            ),
        )
        val revisionChanged = MediaLibraryStore.movies.value.first { it.uri == docUri }
        assertNull(revisionChanged.sha256)
        assertEquals("rev-b", revisionChanged.contentRevision)

        MediaLibraryStore.add(
            LibraryMovie(
                uri = "content://media/external/video/media/33",
                name = "D",
                sizeBytes = 100L,
                durationMs = 5_000L,
                sha256 = "old-d",
                contentRevision = "rev-c",
            ),
        )
        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = "content://media/external/video/media/33",
                    name = "D",
                    sizeBytes = 100L,
                    durationMs = 5_000L,
                    sha256 = null,
                    contentRevision = null,
                ),
            ),
        )
        val missingIncomingRevision = MediaLibraryStore.movies.value.first { it.uri.endsWith("/33") }
        assertEquals("old-d", missingIncomingRevision.sha256)
        assertEquals("rev-c", missingIncomingRevision.contentRevision)
    }

    @Test
    fun `commit invalidation paths update hash revision and size changes`() {
        MediaLibraryStore.add(
            LibraryMovie(
                uri = mediaUri,
                name = "A",
                sizeBytes = 20L,
                durationMs = 5_000L,
                addedAt = 1L,
                sha256 = "same",
                contentRevision = "r1",
                accessLost = false,
            ),
        )

        MediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "A",
            info = MediaInfo(sizeBytes = 20L, durationMs = 5_000L, sha256 = "other"),
            contentRevision = "r1",
        )
        val hashChanged = MediaLibraryStore.movies.value.single()
        assertEquals("other", hashChanged.sha256)
        assertEquals("r1", hashChanged.contentRevision)

        MediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "A",
            info = MediaInfo(sizeBytes = 20L, durationMs = 5_000L, sha256 = "other"),
            contentRevision = "r2",
        )
        val revisionChanged = MediaLibraryStore.movies.value.single()
        assertEquals("other", revisionChanged.sha256)
        assertEquals("r2", revisionChanged.contentRevision)

        MediaLibraryStore.upsertInfo(
            Uri.parse(mediaUri),
            name = "A",
            info = MediaInfo(sizeBytes = 30L, durationMs = 5_000L, sha256 = "other"),
            contentRevision = "r2",
        )
        val sizeChanged = MediaLibraryStore.movies.value.single()
        assertEquals(30L, sizeChanged.sizeBytes)
        assertEquals("other", sizeChanged.sha256)
        assertEquals("r2", sizeChanged.contentRevision)

        MediaLibraryStore.add(
            LibraryMovie(
                uri = docUri,
                name = "Doc",
                sizeBytes = 20L,
                durationMs = 5_000L,
                addedAt = 1L,
                sha256 = "shared",
                contentRevision = "r1",
                accessLost = true,
            ),
        )
        MediaLibraryStore.add(
            LibraryMovie(
                uri = otherMediaUri,
                name = "Media",
                sizeBytes = 20L,
                durationMs = 5_000L,
                addedAt = 1L,
                sha256 = "shared",
                contentRevision = "r1",
                accessLost = false,
            ),
        )
        val accessChanged = MediaLibraryStore.movies.value.first { it.uri == otherMediaUri }
        assertEquals("shared", accessChanged.sha256)
        assertFalse(accessChanged.accessLost)
    }

    @Test
    fun `markPlayed defaults to current time and reorders the library`() {
        MediaLibraryStore.add(LibraryMovie(mediaUri, "A", addedAt = 10L))
        MediaLibraryStore.add(LibraryMovie(docUri, "B", addedAt = 20L))

        MediaLibraryStore.markPlayed(Uri.parse(docUri))

        val played = MediaLibraryStore.movies.value.first { it.uri == docUri }
        assertNotEquals(null, played.lastPlayedAt)
        assertTrue((played.lastPlayedAt ?: 0L) > 0L)
        assertEquals(docUri, MediaLibraryStore.movies.value.first().uri)
    }

    @Test
    fun `releasing a previous grant before initialization keeps the permission`() = runBlocking {
        grant(docUri)
        MediaLibraryStore.resetForTests()

        MediaLibraryStore.setSelectedGrant(docUri)
        MediaLibraryStore.setSelectedGrant(mediaUri)
        MediaLibraryStore.init(context)

        assertTrue(
            "uninitialized store must not release persisted grants",
            MediaLibraryStore.hasPersistedAccess(docUri),
        )
    }
}
