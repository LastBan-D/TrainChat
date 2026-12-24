package dev.trainchat.ui.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Additional branch coverage for sensitive clipboard matching and background cleanup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class SecureUiExtraCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(ClipboardManager::class.java)!!
    private val label get() = context.getString(R.string.join_room_code_label)

    private fun contextWithoutClipboard(): Context = object : ContextWrapper(context) {
        override fun getSystemService(name: String): Any? =
            if (name == Context.CLIPBOARD_SERVICE) null else super.getSystemService(name)
    }

    private fun forceTimestamp(clip: ClipData, timestamp: Long) {
        val method = ClipDescription::class.java.getDeclaredMethod("setTimestamp", java.lang.Long.TYPE)
        method.isAccessible = true
        method.invoke(clip.description, timestamp)
    }

    private fun customClip(
        item: ClipData.Item,
        extras: PersistableBundle? = PersistableBundle(),
        mimeTypes: Array<String> = arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN),
    ): ClipData = ClipData(
        ClipDescription(label, mimeTypes),
        item,
    ).apply {
        description.extras = extras
    }

    @After
    fun tearDown() {
        manager.clearPrimaryClip()
        clearSensitiveClipboardOnBackground(context)
    }

    @Test
    fun `missing clipboard manager makes copy and clear helpers no-ops`() {
        manager.setPrimaryClip(ClipData.newPlainText("Keep", "keep"))
        val noClipboard = contextWithoutClipboard()

        copySensitiveClipboard(noClipboard, "secret", clearAfterMs = 600_000)
        assertEquals("keep", manager.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals("Keep", manager.primaryClip?.description?.label?.toString())

        clearSensitiveClipboardIfMatches(noClipboard, "keep")
        assertEquals("keep", manager.primaryClip?.getItemAt(0)?.text?.toString())

        copySensitiveClipboard(context, "active-clip", clearAfterMs = 600_000)
        clearSensitiveClipboardOnBackground(noClipboard)
        assertNotNull("missing manager must not clear the real clipboard", manager.primaryClip)
        manager.clearPrimaryClip()
    }

    @Test
    fun `background cleanup preserves uri and intent items carrying the tracked text`() {
        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        val trackedExtras = manager.primaryClip!!.description.extras!!
        val uriClip = customClip(
            item = ClipData.Item("room-code", null, null, Uri.parse("content://example/clip")),
            extras = trackedExtras,
        )
        manager.setPrimaryClip(uriClip)
        clearSensitiveClipboardOnBackground(context)
        assertNotNull("uri clip must be preserved", manager.primaryClip)
        assertNotNull(manager.primaryClip?.getItemAt(0)?.uri)

        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        val intentExtras = manager.primaryClip!!.description.extras!!
        val intentClip = customClip(
            item = ClipData.Item("room-code", null, Intent(Intent.ACTION_VIEW), null),
            extras = intentExtras,
        )
        manager.setPrimaryClip(intentClip)
        clearSensitiveClipboardOnBackground(context)
        assertNotNull("intent clip must be preserved", manager.primaryClip)
        assertNotNull(manager.primaryClip?.getItemAt(0)?.intent)
        manager.clearPrimaryClip()
    }

    @Test
    fun `background cleanup fallback rejects non plain or multi mime clips`() {
        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        val activeTimestamp = manager.primaryClip!!.description.timestamp
        val multiMime = customClip(
            item = ClipData.Item("room-code"),
            extras = PersistableBundle(),
            mimeTypes = arrayOf(ClipDescription.MIMETYPE_TEXT_PLAIN, "application/octet-stream"),
        )
        manager.setPrimaryClip(multiMime)
        val storedMulti = manager.primaryClip!!
        forceTimestamp(storedMulti, activeTimestamp)
        clearSensitiveClipboardOnBackground(context)
        assertNotNull("multi mime fallback must be rejected", manager.primaryClip)

        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        val nextTimestamp = manager.primaryClip!!.description.timestamp
        val otherMime = customClip(
            item = ClipData.Item("room-code"),
            extras = PersistableBundle(),
            mimeTypes = arrayOf("application/octet-stream"),
        )
        manager.setPrimaryClip(otherMime)
        val storedOther = manager.primaryClip!!
        forceTimestamp(storedOther, nextTimestamp)
        clearSensitiveClipboardOnBackground(context)
        assertNotNull("non plain mime fallback must be rejected", manager.primaryClip)
        manager.clearPrimaryClip()
    }

    @Test
    fun `clearIfMatches tolerates missing active clip and mismatched active text`() {
        copySensitiveClipboard(context, "one", clearAfterMs = 600_000)
        clearSensitiveClipboardIfMatches(context, "one")
        assertNull("matching tracked clip must be cleared", manager.primaryClip)

        // activeSensitiveClip is now null; matching clip must still be cleared.
        manager.setPrimaryClip(ClipData.newPlainText(label, "two"))
        clearSensitiveClipboardIfMatches(context, "two")
        assertNull("matching clip without active record must be cleared", manager.primaryClip)

        // Newer active clip with another text must survive older clipping.
        copySensitiveClipboard(context, "alpha", clearAfterMs = 600_000)
        copySensitiveClipboard(context, "beta", clearAfterMs = 600_000)
        val betaClip = manager.primaryClip!!
        manager.setPrimaryClip(ClipData.newPlainText(label, "alpha"))
        clearSensitiveClipboardIfMatches(context, "alpha")
        assertNull(manager.primaryClip)

        manager.setPrimaryClip(betaClip)
        clearSensitiveClipboardOnBackground(context)
        assertNull("active beta clip must remain tracked after clearing alpha", manager.primaryClip)
    }

    @Test
    fun `clearIfMatches ignores uri clip without matching text`() {
        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        val uriClip = customClip(
            item = ClipData.Item(Uri.parse("content://example/clip")),
            extras = manager.primaryClip!!.description.extras,
        )
        manager.setPrimaryClip(uriClip)
        clearSensitiveClipboardIfMatches(context, "room-code")
        assertNotNull(manager.primaryClip)
        assertNotNull(manager.primaryClip?.getItemAt(0)?.uri)
        manager.clearPrimaryClip()
    }

    @Test
    fun `timer fallback clears matching plain clip and ignores foreign items`() {
        val looper = shadowOf(Looper.getMainLooper())

        copySensitiveClipboard(context, "fallback", clearAfterMs = 1_000)
        val stored = manager.primaryClip!!
        val activeTimestamp = stored.description.timestamp
        stored.description.extras?.clear()
        forceTimestamp(stored, activeTimestamp)
        looper.idleFor(Duration.ofMillis(1_001))
        assertNull("plain clip with matching timestamp must clear on timer", manager.primaryClip)

        copySensitiveClipboard(context, "room-code", clearAfterMs = 1_000)
        val uriExtras = manager.primaryClip!!.description.extras
        manager.setPrimaryClip(
            customClip(
                item = ClipData.Item("room-code", null, null, Uri.parse("content://example/clip")),
                extras = uriExtras,
            ),
        )
        looper.idleFor(Duration.ofMillis(1_001))
        assertNotNull("timer must not clear uri clip", manager.primaryClip)

        copySensitiveClipboard(context, "room-code", clearAfterMs = 1_000)
        val intentExtras = manager.primaryClip!!.description.extras
        manager.setPrimaryClip(
            customClip(
                item = ClipData.Item("room-code", null, Intent(Intent.ACTION_VIEW), null),
                extras = intentExtras,
            ),
        )
        looper.idleFor(Duration.ofMillis(1_001))
        assertNotNull("timer must not clear intent clip", manager.primaryClip)
        manager.clearPrimaryClip()
    }

    @Test
    fun `timer ignores clipboard cleared before deadline`() {
        val looper = shadowOf(Looper.getMainLooper())
        copySensitiveClipboard(context, "transient", clearAfterMs = 500)
        manager.clearPrimaryClip()

        looper.idleFor(Duration.ofMillis(501))

        assertNull(manager.primaryClip)
    }

    @Test
    fun `background registration from worker thread posts to main looper`() {
        val field = Class.forName("dev.trainchat.ui.util.SecureUiKt")
            .getDeclaredField("backgroundClearanceRegistered")
            .apply { isAccessible = true }
        val previous = field.getBoolean(null)
        field.setBoolean(null, false)
        val error = AtomicReference<Throwable?>()
        try {
            val worker = Thread {
                try {
                    copySensitiveClipboard(context, "worker-secret", clearAfterMs = 600_000)
                } catch (thrown: Throwable) {
                    error.set(thrown)
                }
            }
            worker.start()
            worker.join(5_000)
            shadowOf(Looper.getMainLooper()).idle()

            assertNull("worker copy failed: ${error.get()}", error.get())
            assertTrue("registration must complete on main looper", field.getBoolean(null))
            assertEquals("worker-secret", manager.primaryClip?.getItemAt(0)?.text?.toString())
        } finally {
            field.setBoolean(null, previous)
            manager.clearPrimaryClip()
        }
    }
}
