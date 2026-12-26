package dev.trainchat.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaLibraryThumbnailInvalidationTest {

    private lateinit var context: Context
    private val documentUri = "content://com.android.providers.media.documents/document/video%3A21"
    private val otherUri = "content://media/external/video/media/21"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        MediaLibraryStore.resetForTests()
        ThumbnailLoader.resetForTests()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        MediaLibraryStore.init(context)
    }

    @After
    fun tearDown() {
        MediaLibraryStore.resetForTests()
        ThumbnailLoader.resetForTests()
    }

    @Test
    fun `markAccessLost invalidates only that thumbnail once`() {
        MediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "doc.mp4", addedAt = 1))
        MediaLibraryStore.add(LibraryMovie(uri = otherUri, name = "media.mp4", addedAt = 2))
        val docVersion = ThumbnailLoader.version(Uri.parse(documentUri)).value
        val otherVersion = ThumbnailLoader.version(Uri.parse(otherUri)).value

        MediaLibraryStore.markAccessLost(documentUri)

        assertTrue(ThumbnailLoader.version(Uri.parse(documentUri)).value > docVersion)
        assertEquals("unrelated thumbnail must not be invalidated", otherVersion, ThumbnailLoader.version(Uri.parse(otherUri)).value)
        val afterLoss = ThumbnailLoader.version(Uri.parse(documentUri)).value
        MediaLibraryStore.markAccessLost(documentUri)
        assertEquals("repeated markAccessLost is idempotent", afterLoss, ThumbnailLoader.version(Uri.parse(documentUri)).value)
    }

    @Test
    fun `refreshAccessState invalidates thumbnail when persisted grant is lost`() = runBlocking {
        val uri = Uri.parse(documentUri)
        runCatching {
            context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        MediaLibraryStore.add(LibraryMovie(uri = documentUri, name = "doc.mp4", addedAt = 1))
        val before = ThumbnailLoader.version(uri).value

        MediaLibraryStore.refreshAccessState()

        assertTrue(MediaLibraryStore.movies.value.single().accessLost)
        assertTrue(ThumbnailLoader.version(uri).value > before)
    }

    @Test
    fun `content revision change invalidates thumbnail`() {
        val uri = Uri.parse(otherUri)
        MediaLibraryStore.add(
            LibraryMovie(uri = otherUri, name = "media.mp4", sizeBytes = 10L, contentRevision = "rev-1", addedAt = 1),
        )
        val before = ThumbnailLoader.version(uri).value

        MediaLibraryStore.upsertInfo(
            uri = uri,
            name = "media.mp4",
            info = dev.trainchat.proto.MediaInfo(name = "media.mp4", sizeBytes = 10L),
            contentRevision = "rev-2",
        )

        assertTrue(ThumbnailLoader.version(uri).value > before)
    }
}
