package dev.trainchat

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.di.AppGraph
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartupRecoveryTest {

    @get:Rule
    val composeTestRule = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun resetGraph() {
        AppGraph.resetForTests()
    }

    @After
    fun tearDown() {
        AppGraph.resetForTests()
    }

    @Test
    fun keystoreFailureOnBothStartupAttemptsShowsRetryAndLaterOpensHome() {
        var attempts = 0
        AppGraph.initAttemptHook = {
            attempts += 1
            if (attempts <= 2) error("injected keystore failure")
        }
        val title = context.getString(R.string.startup_recovery_title)
        val retry = context.getString(R.string.action_retry)
        val homeText = context.getString(R.string.home_tagline)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            composeTestRule.onNodeWithText(title).assertIsDisplayed()
            composeTestRule.onNodeWithText(retry).performClick()
            composeTestRule.waitForIdle()
            // Second initialization attempt fails too: the recovery screen stays.
            composeTestRule.onNodeWithText(title).assertIsDisplayed()

            composeTestRule.onNodeWithText(retry).performClick()
            composeTestRule.waitUntil(timeoutMillis = 10_000) { AppGraph.isInitialized }
            composeTestRule.waitForIdle()
            assertTrue(AppGraph.isInitialized)
            composeTestRule.onNodeWithText(homeText).assertIsDisplayed()
        } finally {
            scenario.close()
        }
    }
}
