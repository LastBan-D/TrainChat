package dev.trainchat.ui.util

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MediaLibraryStore
import java.time.Duration
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Branch coverage for the sensitive clipboard timer and FLAG_SECURE screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class SecureUiTimerAndScreenTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val manager get() = context.getSystemService(ClipboardManager::class.java)!!
    private val label get() = context.getString(R.string.join_room_code_label)

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
    }

    @Test
    fun `timer clears only the exact tracked clip and preserves foreign clips`() {
        val looper = shadowOf(Looper.getMainLooper())

        copySensitiveClipboard(context, "room-secret", clearAfterMs = 60_000)
        manager.setPrimaryClip(ClipData.newPlainText("Other app", "room-secret"))
        looper.idleFor(Duration.ofMillis(61_000))
        assertEquals("foreign label clip must survive timer", "Other app", manager.primaryClip?.description?.label?.toString())

        copySensitiveClipboard(context, "room-secret", clearAfterMs = 60_000)
        val html = ClipData.newHtmlText(label, "room-secret", "<b>room-secret</b>")
        manager.setPrimaryClip(html)
        looper.idleFor(Duration.ofMillis(61_000))
        assertNotNull("html clip must survive timer", manager.primaryClip)

        copySensitiveClipboard(context, "room-secret", clearAfterMs = 60_000)
        val multi = ClipData.newPlainText(label, "room-secret").apply { addItem(ClipData.Item("extra")) }
        manager.setPrimaryClip(multi)
        looper.idleFor(Duration.ofMillis(61_000))
        assertNotNull("multi-item clip must survive timer", manager.primaryClip)

        copySensitiveClipboard(context, "room-secret", clearAfterMs = 60_000)
        looper.idleFor(Duration.ofMillis(61_000))
        assertNull("exact tracked clip must be cleared by timer", manager.primaryClip)
    }

    @Test
    fun `SecureScreen sets and clears FLAG_SECURE and autofill exclusion`() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitForIdle()
            lateinit var window: Window
            var originalAutofill = View.IMPORTANT_FOR_AUTOFILL_AUTO
            scenario.onActivity { activity ->
                window = activity.window
                originalAutofill = window.decorView.importantForAutofill
                activity.setContent { SecureScreen(disableAutofill = true) }
            }
            compose.waitForIdle()
            assertTrue("FLAG_SECURE must be set", window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertEquals(
                "autofill must be excluded while secure",
                View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS,
                window.decorView.importantForAutofill,
            )

            scenario.onActivity { activity -> activity.setContent { } }
            compose.waitForIdle()
            assertEquals("FLAG_SECURE must be cleared on dispose", 0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals("autofill setting must be restored on dispose", originalAutofill, window.decorView.importantForAutofill)
        } finally {
            scenario.close()
        }
    }
}
