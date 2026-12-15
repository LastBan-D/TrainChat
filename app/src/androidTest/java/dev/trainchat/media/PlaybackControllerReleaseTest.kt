package dev.trainchat.media

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.service.PlaybackService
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
    fun playbackServicePublishesSessionAndReleasesPlayerWhenDestroyed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = Intent(context, PlaybackService::class.java)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            context.startService(intent)
        }
        val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
        while (PlaybackController.peek() == null && android.os.SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(50)
        }
        assertNotNull("service should eagerly publish a MediaSession", PlaybackController.peek())
        assertNotNull(PlaybackController.mediaSession(context))

        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            context.stopService(intent)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val releaseDeadline = android.os.SystemClock.elapsedRealtime() + 5_000
        while (PlaybackController.peek() != null && android.os.SystemClock.elapsedRealtime() < releaseDeadline) {
            Thread.sleep(50)
        }

        assertNull("service destruction releases the shared player", PlaybackController.peek())
        assertNull(PlaybackController.onStopRequested)
    }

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
