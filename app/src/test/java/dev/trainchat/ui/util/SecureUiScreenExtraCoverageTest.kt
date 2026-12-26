package dev.trainchat.ui.util

import android.content.Context
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.MainActivity
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MediaLibraryStore
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Extra SecureScreen branches for optional autofill and non-activity contexts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class SecureUiScreenExtraCoverageTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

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
    fun `secure flag remains until the last overlapping screen leaves`() {
        val first = mutableStateOf(true)
        val second = mutableStateOf(true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var window: android.view.Window
            scenario.onActivity { activity ->
                window = activity.window
                activity.setContent {
                    if (first.value) SecureScreen(disableAutofill = true)
                    if (second.value) SecureScreen()
                }
            }
            compose.waitForIdle()
            first.value = false
            compose.waitForIdle()
            assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            second.value = false
            compose.waitForIdle()
            assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    @Test
    fun `SecureScreen without autofill protection leaves decor importance unchanged`() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitForIdle()
            lateinit var window: android.view.Window
            var originalAutofill = 0
            scenario.onActivity { activity ->
                window = activity.window
                originalAutofill = window.decorView.importantForAutofill
                activity.setContent { SecureScreen(disableAutofill = false) }
            }
            compose.waitForIdle()
            assertTrue(window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertEquals(originalAutofill, window.decorView.importantForAutofill)

            scenario.onActivity { activity -> activity.setContent { } }
            compose.waitForIdle()
            assertEquals(0, window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            assertEquals(originalAutofill, window.decorView.importantForAutofill)
        } finally {
            scenario.close()
        }
    }

    @Test
    fun `SecureScreen tolerates non activity context without touching window`() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitForIdle()
            scenario.onActivity { activity ->
                activity.setContent {
                    CompositionLocalProvider(LocalContext provides context.applicationContext) {
                        SecureScreen(disableAutofill = true)
                    }
                }
            }
            compose.waitForIdle()
            scenario.onActivity { activity ->
                assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
            }
            scenario.onActivity { activity -> activity.setContent { } }
            compose.waitForIdle()
        } finally {
            scenario.close()
        }
    }
}
