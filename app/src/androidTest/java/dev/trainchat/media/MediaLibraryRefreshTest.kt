package dev.trainchat.media

import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore.Video.Media
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.di.MovieSelectionCoordinator
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.proto.MediaInfo
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaLibraryRefreshTest {
    @Test
    fun refreshKeepsDistinctFilesAndMergesConfirmedDuplicates() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtureId = "trainchat-refresh-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(fixtureId, mode)
        }
        val resolver = context.contentResolver
        val inserted = mutableListOf<Uri>()

        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)
        try {
            val first = insertVideo(context, inserted, "$fixtureId/first", 1)
            val second = insertVideo(context, inserted, "$fixtureId/second", 2)
            val copy = insertVideo(context, inserted, "$fixtureId/copy", 1)
            assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context) { false })

            val uriStrings = inserted.map(Uri::toString).toSet()
            val scanned = mediaLibraryStore.movies.value.filter { it.uri in uriStrings }
            assertEquals(uriStrings, scanned.map { it.uri }.toSet())
            assertTrue(scanned.all { it.name == "fixture.mp4" && it.sizeBytes == 128L })

            val firstHash = checkNotNull(MediaProbe.sha256(context, first))
            val secondHash = checkNotNull(MediaProbe.sha256(context, second))
            val copyHash = checkNotNull(MediaProbe.sha256(context, copy))
            assertNotEquals(firstHash, secondHash)
            assertEquals(firstHash, copyHash)

            mediaLibraryStore.upsertInfo(first, null, MediaInfo(sha256 = firstHash))
            mediaLibraryStore.upsertInfo(second, null, MediaInfo(sha256 = secondHash))
            mediaLibraryStore.upsertInfo(copy, null, MediaInfo(sha256 = copyHash))
            val deduped = mediaLibraryStore.movies.value.filter { it.uri in uriStrings }
            assertEquals(2, deduped.size)
            assertEquals(setOf(firstHash, secondHash), deduped.map { it.sha256 }.toSet())
        } finally {
            inserted.forEach { resolver.delete(it, null, null) }
            mediaLibraryStore.resetForTests()
            target.deleteSharedPreferences(fixtureId)
        }
    }

    @Test
    fun inPlaceReplacementAtSameUriInvalidatesCachedHash() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val fixtureId = "trainchat-replace-${UUID.randomUUID()}"
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(fixtureId, mode)
        }
        val resolver = context.contentResolver
        val inserted = mutableListOf<Uri>()
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)
        try {
            val uri = insertVideo(context, inserted, "$fixtureId/replace", 1)
            assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context) { false })
            val first = mediaLibraryStore.movies.value.first { it.uri == uri.toString() }
            val firstRevision = first.contentRevision
            assertTrue("provider should expose modification metadata", !firstRevision.isNullOrBlank())
            val oldHash = checkNotNull(MediaProbe.sha256(context, uri))
            mediaLibraryStore.upsertInfo(
                uri,
                null,
                MediaInfo(sha256 = oldHash),
                contentRevision = firstRevision,
            )

            // Wait for provider second-resolution modification time, then replace bytes at the same URI.
            Thread.sleep(1_100)
            val replacement = ByteArray(128) { 2 }
            checkNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(replacement) }
            val sizeAfter = resolver.query(uri, arrayOf(Media.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getLong(0) else null
            }
            assertEquals("provider row must expose the same size", 128L, sizeAfter)
            assertEquals(MediaStoreScanner.RefreshResult.FOUND, MediaStoreScanner.refreshLibrary(context) { false })
            val scanned = mediaLibraryStore.movies.value.first { it.uri == uri.toString() }
            val newHash = checkNotNull(MediaProbe.sha256(context, uri))
            assertNotEquals("fingerprint must reflect replaced bytes", oldHash, newHash)
            val expected = MessageDigest.getInstance("SHA-256").digest(replacement)
                .joinToString("") { "%02x".format(it) }
            assertEquals(expected, newHash)

            // The provider may keep the revision metadata unchanged for same-size, same-second
            // replacement. Selection must never publish the cached old fingerprint and must
            // revalidate bytes for the selected entry.
            val coordinator = MovieSelectionCoordinator(context, this, MovieProbeTokens(), ShaProbeGuard()) {
                MediaProbe.sha256(context, it)
            }
            coordinator.selectLibraryMovie(
                uri,
                scanned.name,
                MediaInfo(name = scanned.name, sizeBytes = 128L, sha256 = oldHash),
                scanned.contentRevision,
            )
            assertNull(
                "selection must not publish a cached fingerprint while revalidating",
                MovieSelectionStore.info.value?.sha256,
            )
            val resolved = kotlinx.coroutines.withTimeout(10_000) {
                MovieSelectionStore.info
                    .filter { it?.sha256 == newHash && MovieSelectionStore.uri.value == uri }
                    .first()
            }
            assertEquals(newHash, resolved?.sha256)
            val refreshed = mediaLibraryStore.movies.value.first { it.uri == uri.toString() }
            assertEquals("selection must refresh the library fingerprint", newHash, refreshed.sha256)
            coordinator.syncSelectedMovie(
                uri,
                refreshed.name,
                MediaInfo(name = refreshed.name, sizeBytes = refreshed.sizeBytes, sha256 = refreshed.sha256),
                refreshed.contentRevision,
            )
            assertEquals(newHash, MovieSelectionStore.info.value?.sha256)
            assertNotEquals(
                "the retired fingerprint must no longer be published",
                oldHash,
                MovieSelectionStore.info.value?.sha256,
            )
        } finally {
            mediaLibraryStore.resetForTests()
            MovieSelectionStore.clear()
            inserted.forEach { resolver.delete(it, null, null) }
            target.deleteSharedPreferences(fixtureId)
        }
    }

    private fun insertVideo(context: Context, inserted: MutableList<Uri>, folder: String, marker: Byte): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(Media.DISPLAY_NAME, "fixture.mp4")
            put(Media.MIME_TYPE, "video/mp4")
            put(Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/$folder")
            put(Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(Media.EXTERNAL_CONTENT_URI, values))
        inserted.add(uri)
        // The library scan and fingerprint only need distinct file bytes and equal sizes.
        checkNotNull(resolver.openOutputStream(uri)).use { it.write(ByteArray(128) { marker }) }
        assertEquals(1, resolver.update(uri, ContentValues().apply { put(Media.IS_PENDING, 0) }, null, null))
        return uri
    }
}
