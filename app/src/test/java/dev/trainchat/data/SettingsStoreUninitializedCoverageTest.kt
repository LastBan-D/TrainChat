package dev.trainchat.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * SettingsStore без [SettingsStore.init]: все ветки, где prefs == null.
 * В этом классе init намеренно не вызывается, чтобы фасад оставался
 * неинициализированным на всём протяжении тестов. Перед каждым тестом
 * статическое состояние синглтона принудительно сбрасывается, чтобы
 * порядок выполнения тестов в JVM не влиял на результат.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class SettingsStoreUninitializedCoverageTest {

    @Before
    fun ensureUninitialized() {
        resetSettingsStoreSingleton()
    }

    @After
    fun clearCachedState() {
        resetSettingsStoreSingleton()
    }

    @Suppress("UNCHECKED_CAST")
    private fun resetSettingsStoreSingleton() {
        val prefsField = SettingsStore::class.java.getDeclaredField("prefs")
        prefsField.isAccessible = true
        prefsField.set(SettingsStore, null)
        val cacheField = SettingsStore::class.java.getDeclaredField("hostScopedTokens")
        cacheField.isAccessible = true
        (cacheField.get(SettingsStore) as MutableMap<String, String>).clear()
    }

    @Test
    fun `uninitialized getters return their defaults`() {
        assertEquals(0L, SettingsStore.audioOffsetMs)
        assertFalse(SettingsStore.showTextInNotifications)
        assertFalse(SettingsStore.notificationPermissionAsked)
        assertTrue(SettingsStore.keepScreenOnInPlayer)
        assertTrue(SettingsStore.powerSaving)
        assertFalse(SettingsStore.pauseInBackground)
        assertNull(SettingsStore.movieUri)
        assertNull(SettingsStore.movieName)
    }

    @Test
    fun `uninitialized setters are no-ops`() {
        SettingsStore.audioOffsetMs = 250L
        SettingsStore.showTextInNotifications = true
        SettingsStore.notificationPermissionAsked = true
        SettingsStore.keepScreenOnInPlayer = false
        SettingsStore.powerSaving = false
        SettingsStore.pauseInBackground = true
        SettingsStore.movieUri = "content://movie/1"
        SettingsStore.movieName = "Movie"

        assertEquals(0L, SettingsStore.audioOffsetMs)
        assertFalse(SettingsStore.showTextInNotifications)
        assertFalse(SettingsStore.notificationPermissionAsked)
        assertTrue(SettingsStore.keepScreenOnInPlayer)
        assertTrue(SettingsStore.powerSaving)
        assertFalse(SettingsStore.pauseInBackground)
        assertNull(SettingsStore.movieUri)
        assertNull(SettingsStore.movieName)
    }

    @Test
    fun `uninitialized resume position reads and writes do nothing`() {
        assertEquals(0L, SettingsStore.resumePosition("content://videos/1", "rev"))
        assertEquals(0L, SettingsStore.resumePosition("content://videos/1", "rev", migrateLegacy = false))
        SettingsStore.setResumePosition("content://videos/1", 9_000L, "rev")
        assertEquals(0L, SettingsStore.resumePosition("content://videos/1", "rev"))
    }

    @Test
    fun `uninitialized install token is a fresh valid token per call`() {
        val first = SettingsStore.installToken()
        val second = SettingsStore.installToken()

        assertTrue(first.matches(Regex("[0-9a-f]{32}")))
        assertTrue(second.matches(Regex("[0-9a-f]{32}")))
        assertNotEquals("different managers must not share an implicit approval token", first, second)
    }

    @Test
    fun `uninitialized host scoped token is cached per host and distinct across hosts`() {
        val firstA = SettingsStore.hostScopedToken("uninitialized-host-a")
        val secondA = SettingsStore.hostScopedToken("uninitialized-host-a")
        val firstB = SettingsStore.hostScopedToken("uninitialized-host-b")

        assertTrue(firstA.matches(Regex("[0-9a-f]{64}")))
        assertTrue(firstB.matches(Regex("[0-9a-f]{64}")))
        assertEquals(firstA, secondA)
        assertNotEquals(firstA, firstB)
    }

    @Test
    fun `uninitialized install device id is fresh per call`() {
        val first = SettingsStore.installDeviceId()
        val second = SettingsStore.installDeviceId()

        assertTrue(first.isNotBlank())
        assertTrue(second.isNotBlank())
        assertNotEquals(first, second)
    }

    @Test
    fun `uninitialized host pin queries return null and pin writes report success`() {
        assertNull(SettingsStore.pinnedHostKey("0123456789abcdef"))
        assertTrue(SettingsStore.pinHostKeyIfAbsent("0123456789abcdef", "key"))
        assertTrue(SettingsStore.pinHostKey("0123456789abcdef", "other-key"))
        assertNull(SettingsStore.pinnedHostKey("0123456789abcdef"))
    }
}
