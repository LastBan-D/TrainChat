package dev.trainchat.notify

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.media.MediaStoreScanner
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class FallbackLocalizationTest {
    @Test
    fun `english fallback labels cover missing peer and video metadata`() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        assertEquals("Peer", resolvePeerName(context, null))
        assertEquals("Video", MediaStoreScanner.resolveMovieName(context, null))
        assertEquals("Video", MediaStoreScanner.resolveMovieName(context, " "))
    }
}
