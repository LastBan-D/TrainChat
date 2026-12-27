package dev.trainchat.di

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.mediaLibraryStore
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
        appGraph.resetForTests()
        appGraph.consumeOpenChat(appGraph.openChatEvents.value)
        appGraph.markPendingOpenChat(false)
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
        appGraph.consumeOpenChat(appGraph.openChatEvents.value)
        appGraph.markPendingOpenChat(false)
        mediaLibraryStore.resetForTests()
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
        assertFalse(appGraph.isChatSessionReady())
        appGraph.requestOpenChat()
        assertEquals("request before init must be deferred", 0, appGraph.openChatEvents.value)

        val failure = IllegalStateException("injected startup failure")
        appGraph.initAttemptHook = { throw failure }
        assertEquals(failure, runCatching { appGraph.init(context) }.exceptionOrNull())
        assertFalse(appGraph.isInitialized)

        appGraph.initAttemptHook = null
        appGraph.init(context)
        assertTrue(appGraph.isInitialized)
        assertEquals("deferred open must be delivered on successful init", 1, appGraph.openChatEvents.value)
        appGraph.consumeOpenChat(1)
        assertEquals("consumed tick must reset counter", 0, appGraph.openChatEvents.value)
        appGraph.consumeOpenChat(42)
        assertEquals("stale tick must not reset counter", 0, appGraph.openChatEvents.value)
    }

    @Test
    fun `guards ignore notification and movie actions before initialization`() {
        val uri = Uri.parse("content://movie/1")
        appGraph.requestOpenChat()
        appGraph.markPendingOpenChat(true)
        assertTrue(appGraph.pendingOpenChat.value)
        appGraph.markPendingOpenChat(false)
        assertFalse(appGraph.pendingOpenChat.value)
        assertFalse(appGraph.hasSavedSession())
        assertFalse(appGraph.restoreLastSession())
        appGraph.refreshSessionNotification()
        appGraph.disconnectFromNotification("stale")
        appGraph.ensureMovieSha(uri)
        appGraph.selectPickedMovie(uri)
        appGraph.selectLibraryMovie(uri, "Фильм", null, null)
        appGraph.syncSelectedMovie(uri, "Фильм", null, null)
        appGraph.releaseMovieGrantUnlessSelected(uri.toString())
        appGraph.setAppVisible(false)
        assertEquals("no open event before init", 0, appGraph.openChatEvents.value)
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
        appGraph.init(context)
        var result: Boolean? = null
        val payload = PairingPayload(
            port = 5555,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 4 }),
            displayName = "Зал",
        )
        appGraph.sendFromNotification(
            roomId = dev.trainchat.crypto.RoomId.of(payload),
            processToken = "wrong-process",
            sessionInstanceId = "s1",
            text = "Привет",
            onResult = { result = it },
        )
        assertEquals("foreign process must be rejected", false, result)

        appGraph.sendFromNotification(
            roomId = "",
            processToken = appGraph.notificationProcessToken,
            sessionInstanceId = "s1",
            text = "Привет",
            onResult = { result = it },
        )
        assertEquals("blank room must be rejected", false, result)
    }

    @Test
    fun `initialized graph exposes stable process token and notification guards`() {
        appGraph.init(context)
        val token = appGraph.notificationProcessToken
        assertTrue("process token must be a non-blank identifier", token.isNotBlank())
        assertEquals("process token must be stable per process", token, appGraph.notificationProcessToken)
        appGraph.setAppVisible(true)
        appGraph.refreshSessionNotification()
        appGraph.disconnectFromNotification("stale-session-id")
        appGraph.retryChatHistory()
        assertFalse("idle graph is not ready for chat", appGraph.isChatSessionReady())
    }

    @Test
    fun `movie actions after initialization with missing uri grant settle deterministically`() {
        appGraph.init(context)
        val picked = Uri.parse("content://missing/movie.mp4")
        appGraph.selectPickedMovie(picked)
        awaitUntil { !MovieSelectionStore.probing.value }
        assertNull("unavailable picker result must not leave a selection", MovieSelectionStore.uri.value)

        val library = Uri.parse("content://missing/library.mp4")
        appGraph.selectLibraryMovie(library, "Фильм", null, null)
        appGraph.syncSelectedMovie(library, "Фильм", null, null)
        appGraph.ensureMovieSha(library)
        appGraph.releaseMovieGrantUnlessSelected(library.toString())
        awaitUntil { MovieSelectionStore.accessLost.value }

        assertEquals(library, MovieSelectionStore.uri.value)
        assertEquals("Фильм", MovieSelectionStore.name.value)
        assertTrue("missing SAF grant must be visible on the selection", MovieSelectionStore.accessLost.value)
        val movie = mediaLibraryStore.movies.value.single()
        assertEquals(library.toString(), movie.uri)
        assertTrue("missing SAF grant must be recorded on the library entry", movie.accessLost)
    }
}
