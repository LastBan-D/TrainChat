package dev.trainchat.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackControllerTest {

    @After
    fun releasePlayer() {
        PlaybackController.release()
    }

    @Test
    fun `player is created once and released explicitly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = PlaybackController.generation.value

        val first = PlaybackController.get(context)
        val second = PlaybackController.get(context)
        assertSame("get возвращает один и тот же ExoPlayer", first, second)
        assertNotNull(PlaybackController.peek())

        PlaybackController.release()

        assertNull("после release плеер освобождён", PlaybackController.peek())
        assertEquals(before + 1, PlaybackController.generation.value)
        PlaybackController.release()
        assertEquals(before + 2, PlaybackController.generation.value)
    }

    @Test
    fun `submitted content is tracked separately from ready content and clears on release`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PlaybackController.release()
        val player = PlaybackController.get(context)
        val uri = "content://document/video"
        assertNull(PlaybackController.submittedContent.value)
        assertNull(PlaybackController.preparedContent.value)
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, uri, 1L))
        org.junit.Assert.assertTrue(PlaybackController.submit(player, uri, 2L))
        assertEquals(PlaybackController.PreparedContent(uri, 2L), PlaybackController.submittedContent.value)
        assertNull("submitted item must not be advertised as ready", PlaybackController.preparedContent.value)
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, uri, 2L))
        org.junit.Assert.assertFalse("same item is not resubmitted", PlaybackController.submit(player, uri, 2L))
        PlaybackController.release()
        assertNull(PlaybackController.submittedContent.value)
        assertNull(PlaybackController.preparedContent.value)
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, uri, 2L))
    }

    @Test
    fun `player token identifies the instance while frame generation tracks content`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PlaybackController.release()

        val player = PlaybackController.get(context)
        val token = PlaybackController.playerToken.value
        org.junit.Assert.assertTrue("an active player has a positive token", token > 0)
        val generation = PlaybackController.frameGeneration.value

        org.junit.Assert.assertTrue(PlaybackController.submit(player, "content://document/a", 1L))
        assertEquals("a new media item keeps the same player", token, PlaybackController.playerToken.value)
        org.junit.Assert.assertTrue(PlaybackController.frameGeneration.value > generation)
        org.junit.Assert.assertTrue(PlaybackController.submit(player, "content://document/b", 2L))
        assertEquals(token, PlaybackController.playerToken.value)

        PlaybackController.release()
        assertEquals("release retires the token", 0L, PlaybackController.playerToken.value)
        PlaybackController.get(context)
        org.junit.Assert.assertTrue(
            "a replacement player gets a new token",
            PlaybackController.playerToken.value > token,
        )
        PlaybackController.release()
    }
}
