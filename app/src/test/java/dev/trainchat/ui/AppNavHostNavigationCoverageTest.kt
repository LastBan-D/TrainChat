package dev.trainchat.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.MainActivity
import dev.trainchat.R
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Integration-level navigation coverage through the real AppNavHost and bottom tabs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class AppNavHostNavigationCoverageTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private fun str(id: Int) = context.getString(id)

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
    }

    @After
    fun tearDown() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
    }

    private fun openTab(label: String) {
        compose.onNodeWithContentDescription(label, useUnmergedTree = true).performClick()
        compose.waitForIdle()
    }

    @Test
    fun `bottom navigation switches between all root routes in AppNavHost`() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitForIdle()
            compose.onNodeWithText(str(R.string.home_tagline)).assertIsDisplayed()

            openTab(str(R.string.common_library))
            compose.waitUntil(5_000) {
                compose.onNodeWithText(str(R.string.lib_empty_title)).isDisplayed()
            }

            openTab(str(R.string.common_rooms))
            compose.onNodeWithText(str(R.string.common_create_room)).assertIsDisplayed()

            openTab(str(R.string.common_settings))
            compose.onNodeWithText(str(R.string.settings_section_sound)).assertIsDisplayed()

            openTab(str(R.string.common_home))
            compose.onNodeWithText(str(R.string.home_tagline)).assertIsDisplayed()
        } finally {
            scenario.close()
        }
    }
}
