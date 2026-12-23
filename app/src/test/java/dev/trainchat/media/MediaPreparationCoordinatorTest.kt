package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.SettingsStore
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MediaPreparationCoordinatorTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SettingsStore.init(context)
        MovieSelectionStore.clear()
        PlaybackController.release()
    }

    @After
    fun tearDown() {
        PlaybackController.release()
        MovieSelectionStore.clear()
    }

    @Test
    fun `coordinator binds selection without Player screen and ignores metadata-only rename`() = runTest {
        val player = PlaybackController.get(context)
        MediaPreparationCoordinator(
            scope = backgroundScope,
            isConnected = { false },
            markPlayed = {},
            resumePosition = { _, _ -> 0L },
            saveResumePosition = { _, _, _ -> },
        ).start()
        runCurrent()

        val uri = Uri.parse("content://test/video")
        val info = MediaInfo(name = "movie.mp4", sizeBytes = 10L, sha256 = "a".repeat(64))
        MovieSelectionStore.select(uri, "movie.mp4", info, "revision-1")
        runCurrent()

        val generation = MovieSelectionStore.contentGeneration.value
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), generation),
            PlaybackController.submittedContent.value,
        )
        val mediaId = player.currentMediaItem?.mediaId
        val frameGeneration = PlaybackController.frameGeneration.value

        MovieSelectionStore.update("renamed.mp4", info.copy(name = "renamed.mp4"), "revision-1")
        runCurrent()

        assertEquals("label change must not change content generation", generation, MovieSelectionStore.contentGeneration.value)
        assertEquals("label change must not replace the media item", mediaId, player.currentMediaItem?.mediaId)
        assertEquals("label change must not reset rendered-frame tracking", frameGeneration, PlaybackController.frameGeneration.value)
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), generation),
            PlaybackController.submittedContent.value,
        )

        MovieSelectionStore.setContentRevision("revision-2")
        runCurrent()

        val replacedGeneration = MovieSelectionStore.contentGeneration.value
        assertEquals(
            PlaybackController.PreparedContent(uri.toString(), replacedGeneration),
            PlaybackController.submittedContent.value,
        )
        assertNotEquals("content replacement must submit a new item", mediaId, player.currentMediaItem?.mediaId)
        assertNotEquals(frameGeneration, PlaybackController.frameGeneration.value)
    }
}
