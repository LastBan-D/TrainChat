package dev.trainchat.service

import android.app.Notification
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaNotification
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackNotificationTest {
    @Test
    fun `media notification keeps its identity and drops public content`() {
        val content = Notification().apply {
            visibility = Notification.VISIBILITY_PUBLIC
            publicVersion = Notification()
        }
        val media = MediaNotification(PlaybackService.NOTIFICATION_ID, content)

        assertSame(media, media.asPrivatePlaybackNotification())
        assertEquals(Notification.VISIBILITY_PRIVATE, content.visibility)
        assertNull(content.publicVersion)
    }
}
