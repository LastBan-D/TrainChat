package dev.trainchat.di

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Additional AppGraph startup-failure and composition branch coverage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class AppGraphExtraCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        DiagnosticsLog.clear()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        MediaLibraryStore.resetForTests()
        MediaLibraryStore.init(context)
        MovieSelectionStore.clear()
    }

    @After
    fun tearDown() {
        AppGraph.resetForTests()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        DiagnosticsLog.clear()
    }

    @Test
    fun `pre initialized notification and chat guards reject without side effects`() {
        var result: Boolean? = null
        AppGraph.sendFromNotification(
            roomId = "room",
            processToken = AppGraph.notificationProcessToken,
            sessionInstanceId = "session",
            text = "hello",
            onResult = { result = it },
        )
        assertFalse(result ?: true)
        assertTrue(DiagnosticsLog.entries.value.any { it.contains("устаревший быстрый ответ отклонён") })
        assertFalse(AppGraph.isChatSessionReady())
        assertFalse(AppGraph.hasSavedSession())
    }

    @Test
    fun `failed settings open leaves graph uninitialized and retry succeeds`() {
        val failing = FailingPrefsContext(context).apply { failTrainchat = true }
        val error = runCatching { AppGraph.init(failing) }.exceptionOrNull()
        assertNotNull("failed settings open must throw", error)
        assertTrue(error is IllegalStateException)
        assertFalse("failed init must not publish graph", AppGraph.isInitialized)

        failing.failTrainchat = false
        AppGraph.init(failing)
        assertTrue("retry after a startup failure must initialize graph", AppGraph.isInitialized)

        // Connection exists without a room payload: expected-room lambda must yield false.
        assertFalse(AppGraph.chat.isChatReady(room = "some-room", issue = null))
    }

    @Test
    fun `initialized graph reports not ready without payload and stays idle`() {
        AppGraph.init(context)

        assertTrue(AppGraph.isInitialized)
        assertFalse(AppGraph.chat.isChatReady(room = "room", issue = null))
        assertFalse(AppGraph.isChatSessionReady())

        AppGraph.setAppVisible(false)
        AppGraph.setAppVisible(true)
        assertFalse(AppGraph.isChatSessionReady())
    }

    private class FailingPrefsContext(base: Context) : ContextWrapper(base) {
        var failTrainchat = false

        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            if (failTrainchat && name == "trainchat") {
                throw IllegalStateException("prefs broken")
            }
            return super.getSharedPreferences(name, mode)
        }
    }
}
