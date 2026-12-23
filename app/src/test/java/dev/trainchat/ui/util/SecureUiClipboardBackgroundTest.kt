package dev.trainchat.ui.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecureUiClipboardBackgroundTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `sensitive room code clip is cleared when app goes to background`() {
        val manager = context.getSystemService(ClipboardManager::class.java)
        val looper = shadowOf(Looper.getMainLooper())

        copySensitiveClipboard(context, "room-code-with-psk", clearAfterMs = 60_000)
        assertNotNull(manager.primaryClip)
        val extras = manager.primaryClip?.description?.extras
        assertTrue(
            "API 33+ must mark room code clips as sensitive",
            extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true,
        )

        clearSensitiveClipboardOnBackground(context)

        assertNull("backgrounded app must not leave the room code (PSK) in clipboard", manager.primaryClip)
        // The pending timer must not resurrect or clear anything later.
        looper.idleFor(Duration.ofMillis(61_000))
        assertNull(manager.primaryClip)
    }

    @Test
    fun `background cleanup preserves a foreign clip copied afterwards`() {
        val manager = context.getSystemService(ClipboardManager::class.java)

        copySensitiveClipboard(context, "room-code-with-psk", clearAfterMs = 60_000)
        manager.setPrimaryClip(ClipData.newPlainText("Other app", "notes"))

        clearSensitiveClipboardOnBackground(context)

        assertNotNull(manager.primaryClip)
        assertEquals("Other app", manager.primaryClip?.description?.label?.toString())
        assertEquals("notes", manager.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    fun `background cleanup preserves foreign clip with same text but different label`() {
        val manager = context.getSystemService(ClipboardManager::class.java)

        copySensitiveClipboard(context, "room-code-with-psk", clearAfterMs = 60_000)
        manager.setPrimaryClip(ClipData.newPlainText("Other app", "room-code-with-psk"))

        clearSensitiveClipboardOnBackground(context)

        assertEquals("Other app", manager.primaryClip?.description?.label?.toString())
        assertEquals("room-code-with-psk", manager.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @Test
    @Config(sdk = [31])
    fun `api 31 clip still carries sensitive extra and clears on background`() {
        val manager = context.getSystemService(ClipboardManager::class.java)

        copySensitiveClipboard(context, "room-code-api-31", clearAfterMs = 60_000)

        val extras = manager.primaryClip?.description?.extras
        assertTrue(
            "sensitive extra is attachable on API 31 because ClipDescription extras exist since API 24",
            extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true,
        )

        clearSensitiveClipboardOnBackground(context)

        assertNull(manager.primaryClip)
    }
}
