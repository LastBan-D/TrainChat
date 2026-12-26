package dev.trainchat.media

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.trainchat.MainActivity
import dev.trainchat.service.PlaybackService
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class PlaybackNotificationPrivacyTest {
    @get:Rule
    val activity = ActivityScenarioRule(MainActivity::class.java)

    @Test
    fun postedNotificationRemainsPrivateWhenArtworkChanges() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("safPhase") == "privacy")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        val uri = withTimeout(20_000) {
            while (MovieSelectionStore.uri.value == null) delay(50)
            checkNotNull(MovieSelectionStore.uri.value)
        }
        try {
            for (color in listOf(Color.RED, Color.BLUE)) {
                val title = "TrainGrant-$color"
                val artwork = ByteArrayOutputStream()
                Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                    eraseColor(color)
                    compress(Bitmap.CompressFormat.PNG, 100, artwork)
                }
                val metadata = MediaMetadata.Builder().setTitle(title)
                    .setArtworkData(artwork.toByteArray(), MediaMetadata.PICTURE_TYPE_FRONT_COVER).build()
                withContext(Dispatchers.Main) {
                    PlaybackService.start(context)
                    PlaybackController.get(context).apply {
                        repeatMode = Player.REPEAT_MODE_ONE
                        setMediaItem(MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build())
                        prepare()
                        play()
                    }
                }
                withTimeout(20_000) {
                    while (true) {
                        val note = manager.activeNotifications.firstOrNull { it.id == PlaybackService.NOTIFICATION_ID }?.notification
                        if (note != null) {
                            assertEquals(Notification.VISIBILITY_PRIVATE, note.visibility)
                            assertNull(note.publicVersion)
                            if (note.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "TrainChat" &&
                                withContext(Dispatchers.Main) { PlaybackController.get(context).mediaMetadata.title == title }
                            ) {
                                assertNull(note.getLargeIcon())
                                break
                            }
                        }
                        delay(100)
                    }
                }
                if (InstrumentationRegistry.getArguments().getString("checkLock") == "true") {
                    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    val keyguard = context.getSystemService(KeyguardManager::class.java)
                    if (!keyguard.isDeviceLocked) {
                        device.sleep()
                        withTimeout(10_000) { while (!keyguard.isDeviceLocked) delay(100) }
                        device.wakeUp()
                    }
                    check(keyguard.isDeviceSecure && keyguard.isDeviceLocked && device.isScreenOn)
                    check(device.wait(Until.hasObject(By.pkg("com.android.systemui")), 5_000))
                    assertFalse("Private media title visible", device.wait(Until.hasObject(By.textContains("TrainGrant")), 3_000))
                    check(keyguard.isDeviceLocked)
                }
            }
        } finally {
            withContext(Dispatchers.Main) {
                PlaybackController.peek()?.stop()
                context.stopService(Intent(context, PlaybackService::class.java))
            }
        }
        Unit
    }
}
