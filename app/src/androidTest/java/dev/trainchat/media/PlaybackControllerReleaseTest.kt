package dev.trainchat.media

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

/** Player release is exercised on Android because Robolectric cannot service Media3's playback looper. */
@RunWith(AndroidJUnit4::class)
class PlaybackControllerReleaseTest {

    @Test
    fun playerIsReusedAndReleasedExplicitly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val before = PlaybackController.generation.value

        val first = PlaybackController.get(context)
        val second = PlaybackController.get(context)
        assertSame("get returns one ExoPlayer instance", first, second)
        assertNotNull(PlaybackController.peek())

        PlaybackController.release()

        assertNull("release clears the player instance", PlaybackController.peek())
        assertEquals(before + 1, PlaybackController.generation.value)
        PlaybackController.release()
        assertEquals(before + 2, PlaybackController.generation.value)
    }
}
