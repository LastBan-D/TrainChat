package dev.trainchat.data

import androidx.test.core.app.ApplicationProvider
import java.security.MessageDigest
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreCoverageTest {

    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val prefs get() = context.getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE)
    private val validToken = "0123456789abcdef0123456789abcdef"

    @Test
    fun resumePositionsKeepRecentEntries() {
        prefs.edit().apply {
            repeat(500) { putLong("resume_$it", 123L) }
        }.commit()
        SettingsStore.setResumePosition("content://test/one", 555L)
        SettingsStore.setResumePosition("content://test/two", 666L)
        assertEquals(500, prefs.all.keys.count { it.startsWith("resume_") })
        assertEquals(555L, SettingsStore.resumePosition("content://test/one"))
        assertEquals(666L, SettingsStore.resumePosition("content://test/two"))
    }

    @Before
    fun setUp() {
        resetSettingsStoreSingleton()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        SettingsStore.init(context)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
        InstallTokenCipher.setKeySourceForTesting(null)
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
    fun `temporary key failures preserve the exact wrapper and identity on retry`() {
        val wrapped = InstallTokenCipher.encrypt(validToken)
        prefs.edit().putString("install_token", wrapped).commit()
        val unavailable = ProviderException("temporarily unavailable")
        val wrappedFailure = UnrecoverableKeyException().apply { initCause(unavailable) }
        for (error in listOf(unavailable, wrappedFailure, OutOfMemoryError("test"))) {
            InstallTokenCipher.setKeySourceForTesting { throw error }
            assertEquals(error, assertThrows(error.javaClass) { SettingsStore.installToken() })
            assertEquals(wrapped, prefs.getString("install_token", null))
        }
        InstallTokenCipher.setKeySourceForTesting { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
        assertEquals(validToken, SettingsStore.installToken())
    }

    @Test
    fun `permanently unusable key permits a stable replacement`() {
        prefs.edit().putString("install_token", InstallTokenCipher.encrypt(validToken)).commit()
        var attempts = 0
        InstallTokenCipher.setKeySourceForTesting {
            if (++attempts == 1) throw UnrecoverableKeyException()
            SecretKeySpec(ByteArray(32) { 42 }, "AES")
        }
        val replacement = SettingsStore.installToken()
        assertNotEquals(validToken, replacement)
        assertEquals(replacement, SettingsStore.installToken())
    }

    @Test
    fun `corrupt v1 wrapper is replaced by a fresh valid token`() {
        prefs.edit().putString("install_token", "v1:not-base64!!!").commit()

        val token = SettingsStore.installToken()

        assertTrue(token.matches(Regex("[0-9a-f]{32}")))
        assertTrue(prefs.getString("install_token", null)?.startsWith("v1:") == true)
        assertEquals(token, InstallTokenCipher.decrypt(prefs.getString("install_token", null)!!))
    }

    @Test
    fun `wrapped plaintext that fails install token validation is replaced`() {
        prefs.edit().putString("install_token", InstallTokenCipher.encrypt("too-short")).commit()

        val token = SettingsStore.installToken()

        assertTrue(token.matches(Regex("[0-9a-f]{32}")))
        assertNotEquals("too-short", token)
        assertEquals(token, InstallTokenCipher.decrypt(prefs.getString("install_token", null)!!))
    }

    @Test
    fun `plaintext install tokens with invalid length case or alphabet are replaced`() {
        val invalid = listOf(
            validToken.dropLast(1),
            validToken + "0",
            validToken.uppercase(),
            "g".repeat(32),
            "/".repeat(32),
            ":".repeat(32),
            "",
        )
        for (candidate in invalid) {
            prefs.edit().putString("install_token", candidate).commit()
            val token = SettingsStore.installToken()
            assertTrue("candidate '$candidate' must be rejected", token.matches(Regex("[0-9a-f]{32}")))
            assertTrue(prefs.getString("install_token", null)?.startsWith("v1:") == true)
        }
    }

    @Test
    fun `valid wrapped install token is returned without rotation`() {
        val wrapped = InstallTokenCipher.encrypt(validToken)
        prefs.edit().putString("install_token", wrapped).commit()

        assertEquals(validToken, SettingsStore.installToken())
        assertEquals(wrapped, prefs.getString("install_token", null))
    }

    @Test
    fun `all scalar settings roundtrip through initialized preferences`() {
        SettingsStore.audioOffsetMs = 120L
        SettingsStore.showTextInNotifications = true
        SettingsStore.notificationPermissionAsked = true
        SettingsStore.keepScreenOnInPlayer = false
        SettingsStore.powerSaving = false
        SettingsStore.pauseInBackground = true
        SettingsStore.movieUri = "content://movie/42"
        SettingsStore.movieName = "Untitled"

        assertEquals(120L, SettingsStore.audioOffsetMs)
        assertTrue(SettingsStore.showTextInNotifications)
        assertTrue(SettingsStore.notificationPermissionAsked)
        assertFalse(SettingsStore.keepScreenOnInPlayer)
        assertFalse(SettingsStore.powerSaving)
        assertTrue(SettingsStore.pauseInBackground)
        assertEquals("content://movie/42", SettingsStore.movieUri)
        assertEquals("Untitled", SettingsStore.movieName)
    }

    @Test
    fun `blank sha is ignored alongside blank revision when reading resume position`() {
        val uri = "content://videos/blank-sha-${System.nanoTime()}"
        SettingsStore.setResumePosition(uri, 12_000L, "  ", "   ")

        assertEquals(12_000L, SettingsStore.resumePosition(uri, null, null))
        assertEquals(12_000L, SettingsStore.resumePosition(uri, "rev", "   "))
    }

    @Test
    fun `blank revision and uppercase padded sha normalize to the same resume slot`() {
        val uri = "content://videos/normalized-${System.nanoTime()}"
        val sha = "ABCDEF0123456789"
        SettingsStore.setResumePosition(uri, 7_000L, "   ", "  $sha  ")

        assertEquals(7_000L, SettingsStore.resumePosition(uri, null, sha.lowercase()))
        assertEquals(7_000L, SettingsStore.resumePosition(uri, "", sha.lowercase()))
        assertEquals(0L, SettingsStore.resumePosition(uri, "other", sha.lowercase()))
    }

    @Test
    fun `negative resume position is clamped to zero`() {
        val uri = "content://videos/negative-${System.nanoTime()}"
        SettingsStore.setResumePosition(uri, -5_000L, "rev")

        assertEquals(0L, SettingsStore.resumePosition(uri, "rev"))
    }

    @Test
    fun `revision only legacy resume key migrates to sha identity`() {
        val uri = "content://videos/revision-only-${System.nanoTime()}"
        val legacyKey = resumeKeyForTests(uri, "rev-1")
        prefs.edit().putLong(legacyKey, 42_000L).commit()

        assertEquals(42_000L, SettingsStore.resumePosition(uri, "rev-1", "abcd"))
        assertFalse(prefs.contains(legacyKey))
        assertTrue(prefs.contains(resumeKeyForTests(uri, "rev-1", "abcd")))
    }

    @Test
    fun `pre 2_4_1 hashCode resume key migrates and is removed`() {
        val uri = "content://videos/hashcode-${System.nanoTime()}"
        val legacyKey = "resume_${uri.hashCode()}"
        prefs.edit().putLong(legacyKey, 15_000L).commit()

        assertEquals(15_000L, SettingsStore.resumePosition(uri, "rev-1"))
        assertFalse(prefs.contains(legacyKey))
        assertTrue(prefs.contains(resumeKeyForTests(uri, "rev-1")))
    }

    @Test
    fun `writing a sha resume slot removes all weaker legacy keys`() {
        val uri = "content://videos/weaker-${System.nanoTime()}"
        val revisionOnly = resumeKeyForTests(uri, "rev-1")
        val uriOnly = resumeKeyForTests(uri)
        val hashCodeKey = "resume_${uri.hashCode()}"
        prefs.edit()
            .putLong(revisionOnly, 10L)
            .putLong(uriOnly, 20L)
            .putLong(hashCodeKey, 30L)
            .commit()

        SettingsStore.setResumePosition(uri, 99_000L, "rev-1", "deadbeef")

        assertFalse(prefs.contains(revisionOnly))
        assertFalse(prefs.contains(uriOnly))
        assertFalse(prefs.contains(hashCodeKey))
        assertEquals(99_000L, SettingsStore.resumePosition(uri, "rev-1", "deadbeef"))
    }

    @Test
    fun `host scoped token matches HMAC of install secret and host id`() {
        val hostId = "a".repeat(64)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SettingsStore.installToken().toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal(hostId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        assertEquals(expected, SettingsStore.hostScopedToken(hostId))
        assertEquals(expected, SettingsStore.hostScopedToken(SettingsStore.installToken(), hostId))
        assertNotEquals(expected, SettingsStore.hostScopedToken(hostId + "x"))
    }

    @Test
    fun `blank stored install device id is regenerated`() {
        prefs.edit().putString("install_device_id", "   ").commit()

        val id = SettingsStore.installDeviceId()

        assertTrue(id.isNotBlank())
        assertEquals(id, prefs.getString("install_device_id", null))
        assertEquals(id, SettingsStore.installDeviceId())
    }

    @Test
    fun `blank host pin keys are rejected`() {
        val roomId = "b".repeat(64)
        assertFalse(SettingsStore.pinHostKeyIfAbsent(roomId, "  "))
        assertFalse(SettingsStore.pinHostKey(roomId, ""))
        assertNull(SettingsStore.pinnedHostKey(roomId))
    }

    @Test
    fun `short room id pins without a legacy alias and rejects a mismatch`() {
        val shortId = "abcd1234"
        assertTrue(SettingsStore.pinHostKeyIfAbsent(shortId, "key-1"))
        assertEquals("key-1", prefs.getString("host_pin_$shortId", null))
        assertTrue(SettingsStore.pinHostKeyIfAbsent(shortId, "key-1"))
        assertFalse(SettingsStore.pinHostKeyIfAbsent(shortId, "key-2"))
        assertTrue(SettingsStore.pinHostKey(shortId, "key-3"))
        assertEquals("key-3", SettingsStore.pinnedHostKey(shortId))
    }

    @Test
    fun `blank canonical pin falls back to legacy short id pin`() {
        val fullId = "12345678" + "c".repeat(56)
        prefs.edit()
            .putString("host_pin_$fullId", "   ")
            .putString("host_pin_12345678", "legacy-key")
            .commit()

        assertEquals("legacy-key", SettingsStore.pinnedHostKey(fullId))
    }

    @Test
    fun `mismatched legacy short id pin is preserved`() {
        val fullId = "12345678" + "d".repeat(56)
        prefs.edit().putString("host_pin_12345678", "legacy-key").commit()

        assertFalse(SettingsStore.pinHostKeyIfAbsent(fullId, "new-key"))
        assertEquals("legacy-key", prefs.getString("host_pin_12345678", null))
        assertFalse(prefs.contains("host_pin_$fullId"))
    }

    @Test
    fun `shouldClearMovieName handles null current and null new uri`() {
        assertFalse(shouldClearMovieName(null, null))
        assertTrue(shouldClearMovieName("content://movie/1", null))
        assertTrue(shouldClearMovieName(null, "content://movie/1"))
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
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return "resume_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    @Test
    fun expiredSessionCannotCreateOrOverwriteHostPin() {
        val room = "01234567"
        assertFalse(SettingsStore.pinHostKeyIfAbsent(room, "stale") { false })
        assertNull(SettingsStore.pinnedHostKey(room))
        prefs.edit().putString("host_pin_$room", "  ").commit()
        assertTrue(SettingsStore.pinHostKeyIfAbsent(room, "current"))
        assertFalse(SettingsStore.pinHostKey(room, "stale") { false })
        assertEquals("current", SettingsStore.pinnedHostKey(room))
    }
}
