package dev.trainchat.ui

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.ui.theme.TrainChatTheme
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Notification rationale must be gated to Android 13+ (POST_NOTIFICATIONS exists only there). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "ru")
@Suppress("DEPRECATION")
class AppNavHostNotificationSdk32Test {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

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
        MediaLibraryStore.init(context)
        MovieSelectionStore.clear()
        AppGraph.init(context)
        SettingsStore.notificationPermissionAsked = false
    }

    @After
    fun tearDown() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun `connected state on pre tiramisu never shows notification rationale`() {
        compose.setContent {
            TrainChatTheme { AppNavHost() }
        }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.home_tagline)).assertExists()

        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.notifications_permission_title)).assertCountEquals(0)
    }
}
