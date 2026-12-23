package dev.trainchat.data

import androidx.test.core.app.ApplicationProvider
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreTest {

    @Before
    fun setUp() {
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        SettingsStore.init(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun `re-picking the same movie keeps its name`() {
        assertFalse(shouldClearMovieName("content://movie/1", "content://movie/1"))
    }

    @Test
    fun `picking another movie clears the previous name`() {
        assertTrue(shouldClearMovieName("content://movie/1", "content://movie/2"))
    }

    @Test
    fun `first pick has no name to keep or clear`() {
        assertTrue(shouldClearMovieName(null, "content://movie/1"))
    }

    @Test
    fun `install device id is stable across calls`() {
        val first = SettingsStore.installDeviceId()
        val second = SettingsStore.installDeviceId()

        assertTrue("id не должен быть пустым", first.isNotBlank())
        assertEquals(
            "после перезапуска процесса id должен совпадать, иначе собеседник " +
                "считает устройство новым и отвергает правки старых сообщений",
            first,
            second,
        )
    }

    @Test
    fun `install token is stable and long enough for reconnection`() {
        val first = SettingsStore.installToken()
        val second = SettingsStore.installToken()

        assertTrue("токен должен быть не короче 32 символов", first.length >= 32)
        assertEquals(first, second)
        assertTrue(
            "токен в prefs хранится только в оболочке Keystore",
            ApplicationProvider.getApplicationContext<android.content.Context>()
                .getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
                .getString("install_token", null)
                ?.startsWith("v1:") == true,
        )
    }

    @Test
    fun `legacy plaintext install token is migrated without rotating it`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
        val legacy = "0123456789abcdef0123456789abcdef"
        prefs.edit().putString("install_token", legacy).commit()

        assertEquals(legacy, SettingsStore.installToken())
        assertTrue(prefs.getString("install_token", null)?.startsWith("v1:") == true)
    }

    @Test
    fun `host signing key pin is stored once and rejects a different key`() {
        val roomId = "pin-room-${System.nanoTime()}"
        val key = "host-key-1"

        assertTrue(SettingsStore.pinHostKeyIfAbsent(roomId, key))
        assertEquals(key, SettingsStore.pinnedHostKey(roomId))
        assertTrue(SettingsStore.pinHostKeyIfAbsent(roomId, key))
        assertFalse(SettingsStore.pinHostKeyIfAbsent(roomId, "host-key-2"))
        assertEquals(key, SettingsStore.pinnedHostKey(roomId))
    }

    @Test
    fun `explicit host signing key replaces a stale tofu pin`() {
        val roomId = "rotate-pin-room-${System.nanoTime()}"
        assertTrue(SettingsStore.pinHostKeyIfAbsent(roomId, "old-key"))
        assertTrue(SettingsStore.pinHostKey(roomId, "new-key"))
        assertEquals("new-key", SettingsStore.pinnedHostKey(roomId))
        assertTrue(SettingsStore.pinHostKeyIfAbsent(roomId, "new-key"))
        assertFalse(SettingsStore.pinHostKeyIfAbsent(roomId, "another-key"))
    }

    @Test
    fun `resume position is keyed by content revision so a replaced file starts over`() {
        val uri = "content://videos/replaced-${System.nanoTime()}"
        SettingsStore.setResumePosition(uri, 1_200_000L, "revision-1")
        assertEquals(1_200_000L, SettingsStore.resumePosition(uri, "revision-1"))
        assertEquals(0L, SettingsStore.resumePosition(uri, "revision-2"))
        SettingsStore.setResumePosition(uri, 30_000L, "revision-2")
        assertEquals(30_000L, SettingsStore.resumePosition(uri, "revision-2"))
        assertEquals(1_200_000L, SettingsStore.resumePosition(uri, "revision-1"))
    }

    @Test
    fun `audio offset survives a store re-read`() {
        SettingsStore.audioOffsetMs = 120L
        assertEquals(120L, SettingsStore.audioOffsetMs)
        SettingsStore.audioOffsetMs = 0L
        assertEquals(0L, SettingsStore.audioOffsetMs)
    }
}
