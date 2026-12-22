package dev.trainchat.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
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
    fun `prepared content generation binds to the active player and clears on release`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PlaybackController.release()
        val player = PlaybackController.get(context)
        val uri = "content://document/video"
        assertNull(PlaybackController.preparedContent.value)
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, uri, 1L))
        PlaybackController.markPrepared(player, uri, 2L)
        org.junit.Assert.assertTrue(PlaybackController.isPreparedFor(player, uri, 2L))
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, uri, 3L))
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, "content://other", 2L))
        PlaybackController.release()
        assertNull(PlaybackController.preparedContent.value)
        org.junit.Assert.assertFalse(PlaybackController.isPreparedFor(player, uri, 2L))
    }
}
