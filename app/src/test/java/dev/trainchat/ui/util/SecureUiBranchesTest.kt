package dev.trainchat.ui.util

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers sensitive clipboard matching/rejection branches and background cleanup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class SecureUiBranchesTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(ClipboardManager::class.java)!!
    private val roomLabel get() = context.getString(R.string.join_room_code_label)

    private fun forcePlainClipTimestamp(clip: ClipData, timestamp: Long) {
        val method = ClipDescription::class.java.getDeclaredMethod("setTimestamp", java.lang.Long.TYPE)
        method.isAccessible = true
        method.invoke(clip.description, timestamp)
    }

    @Test
    fun `clearIfMatches removes only exact sensitive clip`() {
        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        clearSensitiveClipboardIfMatches(context, "other-code")
        val preservedText = manager.primaryClip
        assertNotNull("different text must be preserved", preservedText)
        assertEquals("room-code", preservedText?.getItemAt(0)?.text?.toString())

        clearSensitiveClipboardIfMatches(context, "room-code")
        assertNull("matching sensitive clip must be cleared", manager.primaryClip)

        manager.setPrimaryClip(ClipData.newPlainText("Other app", "room-code"))
        clearSensitiveClipboardIfMatches(context, "room-code")
        val foreign = manager.primaryClip
        assertNotNull("foreign label must be preserved", foreign)
        assertEquals("Other app", foreign?.description?.label?.toString())
        assertEquals("room-code", foreign?.getItemAt(0)?.text?.toString())

        manager.clearPrimaryClip()
        clearSensitiveClipboardIfMatches(context, "room-code")
    }

    @Test
    fun `background cleanup rejects foreign token label multi-item and html clips`() {
        val label = roomLabel

        fun freshTrackedExtras(): PersistableBundle {
            copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
            return manager.primaryClip!!.description.extras!!
        }

        fun setClip(
            extras: PersistableBundle,
            text: String = "room-code",
            textLabel: String = label,
        ): ClipData {
            val clip = ClipData.newPlainText(textLabel, text)
            clip.description.extras = extras
            manager.setPrimaryClip(clip)
            return clip
        }

        fun assertPreserved(expectedLabel: String, expectedText: String?, message: String) {
            val current = manager.primaryClip
            assertNotNull(message, current)
            assertEquals(expectedLabel, current?.description?.label?.toString())
            assertEquals(expectedText, current?.getItemAt(0)?.text?.toString())
        }

        freshTrackedExtras()
        val wrongToken = PersistableBundle().apply {
            putString("dev.trainchat.clip_token", "other-token")
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        setClip(extras = wrongToken)
        clearSensitiveClipboardOnBackground(context)
        assertPreserved(label, "room-code", "foreign token must not be cleared")

        val trackedForLabel = freshTrackedExtras()
        setClip(extras = trackedForLabel, textLabel = "Other label")
        clearSensitiveClipboardOnBackground(context)
        assertPreserved("Other label", "room-code", "foreign label must not be cleared")

        val trackedForText = freshTrackedExtras()
        setClip(extras = trackedForText, text = "other text")
        clearSensitiveClipboardOnBackground(context)
        assertPreserved(label, "other text", "different text must not be cleared")

        val trackedForMulti = freshTrackedExtras()
        val multi = ClipData.newPlainText(label, "room-code").apply {
            addItem(ClipData.Item("extra"))
            description.extras = trackedForMulti
        }
        manager.setPrimaryClip(multi)
        clearSensitiveClipboardOnBackground(context)
        assertPreserved(label, "room-code", "multi-item clip must not be cleared")
        assertEquals(2, manager.primaryClip?.itemCount)

        val trackedForHtml = freshTrackedExtras()
        val htmlClip = ClipData.newHtmlText(label, "room-code", "<b>room-code</b>")
        htmlClip.description.extras = trackedForHtml
        manager.setPrimaryClip(htmlClip)
        clearSensitiveClipboardOnBackground(context)
        assertPreserved(label, "room-code", "html clip must not be cleared")

        val trackedForUri = freshTrackedExtras()
        val uriClip = ClipData.newUri(context.contentResolver, label, Uri.parse("content://x"))
        uriClip.description.extras = trackedForUri
        manager.setPrimaryClip(uriClip)
        clearSensitiveClipboardOnBackground(context)
        assertPreserved(label, null, "uri clip must not be cleared")

        val trackedForIntent = freshTrackedExtras()
        val intentClip = ClipData.newIntent(label, Intent(Intent.ACTION_VIEW))
        intentClip.description.extras = trackedForIntent
        manager.setPrimaryClip(intentClip)
        clearSensitiveClipboardOnBackground(context)
        assertPreserved(label, null, "intent clip must not be cleared")
    }

    @Test
    fun `background cleanup clears exact tracked clip and tolerates missing extras`() {
        copySensitiveClipboard(context, "room-code", clearAfterMs = 600_000)
        clearSensitiveClipboardOnBackground(context)
        assertNull("exact tracked clip must be cleared", manager.primaryClip)

        // No active clip: cleanup is a no-op.
        clearSensitiveClipboardOnBackground(context)

        copySensitiveClipboard(context, "room-code-2", clearAfterMs = 600_000)
        val trackedClip = manager.primaryClip!!
        val trackedTimestamp = trackedClip.description.timestamp
        trackedClip.description.extras?.clear()
        // ShadowClipboardManager refreshes timestamp on setPrimaryClip, so
        // mutate the stored clip in place and pin the original timestamp.
        forcePlainClipTimestamp(trackedClip, trackedTimestamp)
        clearSensitiveClipboardOnBackground(context)
        assertNull("clip without token but with matching timestamp must be cleared", manager.primaryClip)

        copySensitiveClipboard(context, "room-code-3", clearAfterMs = 600_000)
        val activeTimestamp = manager.primaryClip!!.description.timestamp
        val plainClip = ClipData.newPlainText(roomLabel, "room-code-3")
        plainClip.description.extras = PersistableBundle()
        forcePlainClipTimestamp(plainClip, activeTimestamp + 1)
        manager.setPrimaryClip(plainClip)
        val storedPlainClip = manager.primaryClip!!
        forcePlainClipTimestamp(storedPlainClip, activeTimestamp + 1)
        clearSensitiveClipboardOnBackground(context)
        val preserved = manager.primaryClip
        assertNotNull("clip without token and with a different timestamp must be preserved", preserved)
        assertEquals("room-code-3", preserved?.getItemAt(0)?.text?.toString())
    }
}
