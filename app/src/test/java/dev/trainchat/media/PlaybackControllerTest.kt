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
        // Повторный release безопасен.
        PlaybackController.release()
        assertEquals(before + 2, PlaybackController.generation.value)
    }
}
