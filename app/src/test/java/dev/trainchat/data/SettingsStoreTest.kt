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
    fun `new position saved without SHA supersedes the older SHA position`() {
        val uri = "content://movie/resume"
        val sha = "a".repeat(64)
        SettingsStore.setResumePosition(uri, 120_000L, "revision-1", sha)
        SettingsStore.setResumePosition(uri, 240_000L, "revision-1")

        assertEquals(120_000L, SettingsStore.resumePosition(uri, "revision-1", sha, migrateLegacy = false))
        assertEquals(0L, SettingsStore.resumePosition(uri, "revision-2", sha))
        assertEquals(240_000L, SettingsStore.resumePosition(uri, "revision-1", sha))
        assertEquals(240_000L, SettingsStore.resumePosition(uri, "revision-1", sha, migrateLegacy = false))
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
    fun `install device id survives settings reinitialization`() {
        val first = SettingsStore.installDeviceId()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = context.getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
        assertEquals(first, prefs.getString("install_device_id", null))
        SettingsStore.init(context)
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
    fun `same revision replacement does not inherit position when sha changes`() {
        val uri = "content://videos/same-revision-${System.nanoTime()}"
        val sha1 = "a".repeat(64)
        val sha2 = "b".repeat(64)
        SettingsStore.setResumePosition(uri, 120_000L, "revision-1", sha1)
        assertEquals(120_000L, SettingsStore.resumePosition(uri, "revision-1", sha1))
        assertEquals(0L, SettingsStore.resumePosition(uri, "revision-1", sha2))
        SettingsStore.setResumePosition(uri, 45_000L, "revision-1", sha2)
        assertEquals(45_000L, SettingsStore.resumePosition(uri, "revision-1", sha2))
        assertEquals(120_000L, SettingsStore.resumePosition(uri, "revision-1", sha1))
    }

    @Test
    fun `legacy 2_4_1 uri-only resume migrates to the revision key and removes the old key`() {
        val uri = "content://videos/legacy-2541-${System.nanoTime()}"
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
        val legacyKey = resumeKeyForTests(uri)
        prefs.edit().putLong(legacyKey, 60_000L).commit()
        assertTrue(prefs.contains(legacyKey))

        assertEquals(60_000L, SettingsStore.resumePosition(uri, "revision-1"))
        assertFalse("migrated legacy key must be removed", prefs.contains(legacyKey))
        assertTrue(prefs.contains(resumeKeyForTests(uri, "revision-1")))
        assertEquals(60_000L, SettingsStore.resumePosition(uri, "revision-1"))

        val second = "content://videos/legacy-write-${System.nanoTime()}"
        val secondLegacy = resumeKeyForTests(second)
        prefs.edit().putLong(secondLegacy, 10_000L).commit()
        SettingsStore.setResumePosition(second, 20_000L, "revision-1")
        assertFalse("writing a revision key removes the legacy URI-only key", prefs.contains(secondLegacy))
        assertEquals(20_000L, SettingsStore.resumePosition(second, "revision-1"))
    }

    @Test
    fun `legacy uri-only resume migrates to sha identity and migrateLegacy false protects replacement`() {
        val uri = "content://videos/legacy-sha-${System.nanoTime()}"
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
        val legacyKey = resumeKeyForTests(uri)
        prefs.edit().putLong(legacyKey, 90_000L).commit()
        val sha = "c".repeat(64)

        assertEquals(
            0L,
            SettingsStore.resumePosition(uri, "revision-1", sha, migrateLegacy = false),
        )
        assertTrue("migrateLegacy=false must not touch the legacy key", prefs.contains(legacyKey))

        assertEquals(90_000L, SettingsStore.resumePosition(uri, "revision-1", sha))
        assertFalse(prefs.contains(legacyKey))
        assertTrue(prefs.contains(resumeKeyForTests(uri, "revision-1", sha)))
    }

    @Test
    fun `host pin reads legacy short id and migrates to full signing id on write`() {
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
        val fullId = "0123456789abcdef" + "f".repeat(48)
        val shortKey = "host_pin_${fullId.take(8)}"
        prefs.edit().putString(shortKey, "legacy-key").commit()

        assertEquals("legacy-key", SettingsStore.pinnedHostKey(fullId))
        assertTrue(SettingsStore.pinHostKeyIfAbsent(fullId, "legacy-key"))
        assertTrue(prefs.contains("host_pin_$fullId"))
        assertFalse("legacy pin must be removed after migration", prefs.contains(shortKey))
        assertEquals("legacy-key", SettingsStore.pinnedHostKey(fullId))
        assertFalse(SettingsStore.pinHostKeyIfAbsent(fullId, "other-key"))

        prefs.edit().putString(shortKey, "stale-key").commit()
        assertTrue(SettingsStore.pinHostKey(fullId, "rotated-key"))
        assertEquals("rotated-key", SettingsStore.pinnedHostKey(fullId))
        assertFalse(prefs.contains(shortKey))
    }

    private fun resumeKeyForTests(
        uri: String,
        revision: String? = null,
        sha256: String? = null,
    ): String {
        val material = buildString {
            append(uri)
            if (!revision.isNullOrBlank()) {
                append('\n')
                append(revision)
            }
            if (!sha256.isNullOrBlank()) {
                append("\nsha256:")
                append(sha256)
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return "resume_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    @Test
    fun `audio offset survives a store re-read`() {
        SettingsStore.audioOffsetMs = 120L
        assertEquals(120L, SettingsStore.audioOffsetMs)
        SettingsStore.audioOffsetMs = 0L
        assertEquals(0L, SettingsStore.audioOffsetMs)
    }
}
