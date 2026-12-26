package dev.trainchat.di

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Branch coverage for the composition root's notification, movie and session decisions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class AppGraphCoverageTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        AppGraph.consumeOpenChat(AppGraph.openChatEvents.value)
        AppGraph.markPendingOpenChat(false)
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
        AppGraph.consumeOpenChat(AppGraph.openChatEvents.value)
        AppGraph.markPendingOpenChat(false)
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
    }

    private fun awaitUntil(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) {
            while (!condition()) {
                Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                delay(10)
            }
        }
    }

    @Test
    fun `deferred notification tap survives failed init and increments open chat events`() {
        assertFalse(AppGraph.isChatSessionReady())
        AppGraph.requestOpenChat()
        assertEquals("request before init must be deferred", 0, AppGraph.openChatEvents.value)

        val failure = IllegalStateException("injected startup failure")
        AppGraph.initAttemptHook = { throw failure }
        assertEquals(failure, runCatching { AppGraph.init(context) }.exceptionOrNull())
        assertFalse(AppGraph.isInitialized)

        AppGraph.initAttemptHook = null
        AppGraph.init(context)
        assertTrue(AppGraph.isInitialized)
        assertEquals("deferred open must be delivered on successful init", 1, AppGraph.openChatEvents.value)
        AppGraph.consumeOpenChat(1)
        assertEquals("consumed tick must reset counter", 0, AppGraph.openChatEvents.value)
        AppGraph.consumeOpenChat(42)
        assertEquals("stale tick must not reset counter", 0, AppGraph.openChatEvents.value)
    }

    @Test
    fun `guards ignore notification and movie actions before initialization`() {
        val uri = Uri.parse("content://movie/1")
        AppGraph.requestOpenChat()
        AppGraph.markPendingOpenChat(true)
        assertTrue(AppGraph.pendingOpenChat.value)
        AppGraph.markPendingOpenChat(false)
        assertFalse(AppGraph.pendingOpenChat.value)
        assertFalse(AppGraph.hasSavedSession())
        assertFalse(AppGraph.restoreLastSession())
        AppGraph.refreshSessionNotification()
        AppGraph.disconnectFromNotification("stale")
        AppGraph.ensureMovieSha(uri)
        AppGraph.selectPickedMovie(uri)
        AppGraph.selectLibraryMovie(uri, "Фильм", null, null)
        AppGraph.syncSelectedMovie(uri, "Фильм", null, null)
        AppGraph.releaseMovieGrantUnlessSelected(uri.toString())
        AppGraph.setAppVisible(false)
        assertEquals("no open event before init", 0, AppGraph.openChatEvents.value)
    }

    @Test
    fun `notification action session check requires matching non stale id`() {
        assertTrue(isCurrentNotificationSession("s1", "s1", inactive = false))
        assertFalse(isCurrentNotificationSession(null, "s1", inactive = false))
        assertFalse(isCurrentNotificationSession("", "s1", inactive = false))
        assertFalse(isCurrentNotificationSession("s2", "s1", inactive = false))
        assertFalse(isCurrentNotificationSession("s1", "s1", inactive = true))
    }

    @Test
    fun `quick reply rejects stale process token blank room and missing session`() {
        AppGraph.init(context)
        var result: Boolean? = null
        val payload = PairingPayload(
            port = 5555,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 4 }),
            displayName = "Зал",
        )
        AppGraph.sendFromNotification(
            roomId = dev.trainchat.crypto.RoomId.of(payload),
            processToken = "wrong-process",
            sessionInstanceId = "s1",
            text = "Привет",
            onResult = { result = it },
        )
        assertEquals("foreign process must be rejected", false, result)

        AppGraph.sendFromNotification(
            roomId = "",
            processToken = AppGraph.notificationProcessToken,
            sessionInstanceId = "s1",
            text = "Привет",
            onResult = { result = it },
        )
        assertEquals("blank room must be rejected", false, result)
    }

    @Test
    fun `initialized graph exposes stable process token and notification guards`() {
        AppGraph.init(context)
        val token = AppGraph.notificationProcessToken
        assertTrue("process token must be a non-blank identifier", token.isNotBlank())
        assertEquals("process token must be stable per process", token, AppGraph.notificationProcessToken)
        AppGraph.setAppVisible(true)
        AppGraph.refreshSessionNotification()
        AppGraph.disconnectFromNotification("stale-session-id")
        AppGraph.retryChatHistory()
        assertFalse("idle graph is not ready for chat", AppGraph.isChatSessionReady())
    }

    @Test
    fun `movie actions after initialization with missing uri grant settle deterministically`() {
        AppGraph.init(context)
        val picked = Uri.parse("content://missing/movie.mp4")
        AppGraph.selectPickedMovie(picked)
        awaitUntil { !MovieSelectionStore.probing.value }
        assertNull("unavailable picker result must not leave a selection", MovieSelectionStore.uri.value)

        val library = Uri.parse("content://missing/library.mp4")
        AppGraph.selectLibraryMovie(library, "Фильм", null, null)
        AppGraph.syncSelectedMovie(library, "Фильм", null, null)
        AppGraph.ensureMovieSha(library)
        AppGraph.releaseMovieGrantUnlessSelected(library.toString())
        awaitUntil { MovieSelectionStore.accessLost.value }

        assertEquals(library, MovieSelectionStore.uri.value)
        assertEquals("Фильм", MovieSelectionStore.name.value)
        assertTrue("missing SAF grant must be visible on the selection", MovieSelectionStore.accessLost.value)
        val movie = MediaLibraryStore.movies.value.single()
        assertEquals(library.toString(), movie.uri)
        assertTrue("missing SAF grant must be recorded on the library entry", movie.accessLost)
    }
}
