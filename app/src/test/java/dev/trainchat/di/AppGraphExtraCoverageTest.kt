package dev.trainchat.di

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.mediaLibraryStore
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

/** Additional appGraph startup-failure and composition branch coverage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class AppGraphExtraCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        appGraph.resetForTests()
        DiagnosticsLog.clear()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        mediaLibraryStore.resetForTests()
        mediaLibraryStore.init(context)
        MovieSelectionStore.clear()
    }

    @After
    fun tearDown() {
        appGraph.resetForTests()
        mediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        DiagnosticsLog.clear()
    }

    @Test
    fun `pre initialized notification and chat guards reject without side effects`() {
        var result: Boolean? = null
        appGraph.sendFromNotification(
            roomId = "room",
            processToken = appGraph.notificationProcessToken,
            sessionInstanceId = "session",
            text = "hello",
            onResult = { result = it },
        )
        assertFalse(result ?: true)
        assertTrue(DiagnosticsLog.entries.value.any { it.contains("устаревший быстрый ответ отклонён") })
        assertFalse(appGraph.isChatSessionReady())
        assertFalse(appGraph.hasSavedSession())
    }

    @Test
    fun `failed settings open leaves graph uninitialized and retry succeeds`() {
        val failing = FailingPrefsContext(context).apply { failTrainchat = true }
        val error = runCatching { appGraph.init(failing) }.exceptionOrNull()
        assertNotNull("failed settings open must throw", error)
        assertTrue(error is IllegalStateException)
        assertFalse("failed init must not publish graph", appGraph.isInitialized)

        failing.failTrainchat = false
        appGraph.init(failing)
        assertTrue("retry after a startup failure must initialize graph", appGraph.isInitialized)

        // Connection exists without a room payload: expected-room lambda must yield false.
        assertFalse(appGraph.chat.isChatReady(room = "some-room", issue = null))
    }

    @Test
    fun `initialized graph reports not ready without payload and stays idle`() {
        appGraph.init(context)

        assertTrue(appGraph.isInitialized)
        assertFalse(appGraph.chat.isChatReady(room = "room", issue = null))
        assertFalse(appGraph.isChatSessionReady())

        appGraph.setAppVisible(false)
        appGraph.setAppVisible(true)
        assertFalse(appGraph.isChatSessionReady())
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
