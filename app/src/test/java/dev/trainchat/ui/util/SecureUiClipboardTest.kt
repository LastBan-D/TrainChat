package dev.trainchat.ui.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecureUiClipboardTest {

    @Test
    fun `first clipboard timer does not clear second copy with same text`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ClipboardManager::class.java)
        val looper = shadowOf(Looper.getMainLooper())

        copySensitiveClipboard(context, "room-code", clearAfterMs = 60_000)
        looper.idleFor(Duration.ofMillis(30_000))
        copySensitiveClipboard(context, "room-code", clearAfterMs = 60_000)
        // The first timer fires at 60s and must not erase the newer copy.
        looper.idleFor(Duration.ofMillis(31_000))

        val current = manager.primaryClip
        assertNotNull("fresh copy of the same text must survive the first timer", current)
        assertEquals("room-code", current?.getItemAt(0)?.text?.toString())

        // The timer belonging to the second copy still clears it on schedule.
        looper.idleFor(Duration.ofMillis(30_000))
        assertNull(manager.primaryClip)
    }

    @Test
    fun `foreign clip with the same text and another label is not cleared`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(ClipboardManager::class.java)
        val looper = shadowOf(Looper.getMainLooper())

        copySensitiveClipboard(context, "room-code", clearAfterMs = 1_000)
        manager.setPrimaryClip(ClipData.newPlainText("Other app", "room-code"))
        looper.idleFor(Duration.ofMillis(2_000))

        assertNotNull(manager.primaryClip)
        assertEquals("Other app", manager.primaryClip?.description?.label?.toString())
        assertEquals("room-code", manager.primaryClip?.getItemAt(0)?.text?.toString())
    }
}
