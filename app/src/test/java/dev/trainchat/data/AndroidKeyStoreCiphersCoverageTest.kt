package dev.trainchat.data

import android.security.keystore.KeyGenParameterSpec
import android.util.Base64
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.InvalidAlgorithmParameterException
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Enumeration
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Exercises the production Keystore ciphers with a test-only JCE provider named
 * "AndroidKeyStore": Robolectric 4.18 does not ship one, while the production
 * security logic stays completely untouched.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidKeyStoreCiphersCoverageTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun setUp() {
        AndroidKeyStoreHistoryFileCipher.resetKey()
        AndroidKeyStoreCipher.resetKey()
        FakeAndroidKeyStore.entries.clear()
    }

    private fun secretKey(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or
                    android.security.keystore.KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private val fixedLegacyIv = ByteArray(EncryptedFileFormat.IV_BYTES) { 0x11 }

    private fun rawGcm(key: SecretKey, plain: ByteArray, aad: ByteArray? = null): ByteArray = rawGcmWithIv(key, fixedLegacyIv, plain, aad)

    private fun rawGcmWithIv(key: SecretKey, iv: ByteArray, plain: ByteArray, aad: ByteArray? = null): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
        aad?.let { cipher.updateAAD(it) }
        return iv + cipher.doFinal(plain)
    }

    private val magicIv = "TCF\u0002".toByteArray(Charsets.US_ASCII) + ByteArray(8) { it.toByte() }

    @Test
    fun `released history migrates through staging and reopens with authenticated artifacts`() {
        val legacy = File(folder.root, "history.enc")
        val root = File(folder.root, "chat-history")
        fun reopen() = EncryptedMessageStore(file = legacy, roomDirectory = root)
        val message = ChatMessage("id", "caption", 123L, false, MessageStatus.Delivered, imageBase64 = "photo")
        val messages = listOf(message)
        legacy.writeBytes(AndroidKeyStoreHistoryFileCipher.encrypt(encodeHistory("room", messages)))
        assertEquals(messages, (reopen().openRoom("room", 10) as HistoryLoad.Loaded).messages)
        assertTrue(reopen().savePending("room", messages))
        val files = root.walkTopDown().filter { it.isFile && it.extension == "enc" }.toList()
        for (prefix in listOf("manifest", "chunk-", "att-", "index-", "history-")) {
            assertTrue(prefix, files.any { it.name.startsWith(prefix) })
        }
        files.forEach { assertTrue(it.name, EncryptedFileFormat.isArtifact(it.readBytes())) }
        assertEquals(messages, (reopen().openRoom("room", 10) as HistoryLoad.Loaded).messages)
        assertEquals(messages, reopen().loadPending("room"))
        val pending = files.single { it.name.endsWith(".pending.enc") }
        assertTrue(pending.renameTo(File(root, pending.name + ".tmp")))
        assertEquals(messages, reopen().loadPending("room"))
    }

    @Test
    fun `chat artifact requires the same room and file and still reads released v2`() {
        val cipher = AndroidKeyStoreHistoryFileCipher
        val path = "room-a/chunk-1.enc"
        val payload = "history".toByteArray()
        val sealed = cipher.encryptArtifact(path, payload)
        assertTrue(EncryptedFileFormat.isArtifact(sealed))
        assertTrue(payload.contentEquals(cipher.decryptArtifact(path, sealed)))
        assertTrue(payload.contentEquals(cipher.decryptArtifact(path, cipher.encrypt(payload))))
        for (other in listOf("room-b/chunk-1.enc", "room-a/chunk-2.enc", "room-a/manifest.enc", "history-a.pending.enc")) {
            assertThrows(AEADBadTagException::class.java) { cipher.decryptArtifact(other, sealed) }
        }
        assertThrows(CiphertextCorruptedException::class.java) { cipher.decrypt(sealed) }
    }

    @Test
    fun `history cipher round trips current format and reports no rewrite needed`() {
        val plain = "hello history".toByteArray(Charsets.UTF_8)
        val sealed = AndroidKeyStoreHistoryFileCipher.encrypt(plain)

        assertTrue(EncryptedFileFormat.isCurrent(sealed))
        assertFalse(AndroidKeyStoreHistoryFileCipher.needsRewrite(sealed))
        assertEquals("hello history", AndroidKeyStoreHistoryFileCipher.decrypt(sealed).toString(Charsets.UTF_8))
        assertEquals(
            "hello history",
            AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(sealed))
                .bufferedReader().readText(),
        )
    }

    @Test
    fun `history cipher loads an existing keystore key without generating a new one`() {
        val key = secretKey("trainchat_history")
        val legacy = rawGcm(key, "pre-existing key".toByteArray(Charsets.UTF_8))

        assertTrue(AndroidKeyStoreHistoryFileCipher.needsRewrite(legacy))
        assertEquals("pre-existing key", AndroidKeyStoreHistoryFileCipher.decrypt(legacy).toString(Charsets.UTF_8))
    }

    @Test
    fun `history cipher decrypts legacy raw format in byte array and streaming mode`() {
        val sealed = AndroidKeyStoreHistoryFileCipher.encrypt("seed".toByteArray(Charsets.UTF_8))
        val key = secretKey("trainchat_history")
        val legacy = rawGcm(key, "legacy 2.3.x payload".toByteArray(Charsets.UTF_8))

        assertTrue(AndroidKeyStoreHistoryFileCipher.needsRewrite(legacy))
        assertEquals("legacy 2.3.x payload", AndroidKeyStoreHistoryFileCipher.decrypt(legacy).toString(Charsets.UTF_8))
        assertEquals(
            "legacy 2.3.x payload",
            AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(legacy))
                .bufferedReader().readText(),
        )
        assertEquals("seed", AndroidKeyStoreHistoryFileCipher.decrypt(sealed).toString(Charsets.UTF_8))
    }

    @Test
    fun `history cipher decrypting stream rejects truncated headers unknown version and truncated iv`() {
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(byteArrayOf('T'.code.toByte(), 'C'.code.toByte())))
        }
        val unknownVersion = byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), 9) +
            ByteArray(EncryptedFileFormat.MIN_BYTES)
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(unknownVersion))
        }
        val shortIv = byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), EncryptedFileFormat.VERSION.toByte()) +
            ByteArray(4)
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(shortIv))
        }
    }

    @Test
    fun `history cipher decrypting stream rejects truncated legacy iv`() {
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(ByteArray(6)))
        }
    }

    @Test
    fun `history cipher decrypting stream verifies GCM tag at EOF and closes cleanly`() {
        val sealed = AndroidKeyStoreHistoryFileCipher.encrypt("authenticated".toByteArray(Charsets.UTF_8))
        val tampered = sealed.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()

        val stream = AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(tampered))
        try {
            assertThrows(AEADBadTagException::class.java) {
                val buffer = ByteArray(8)
                while (stream.read(buffer) >= 0) {
                    // GCM decryption may release plaintext before EOF; the tag is checked only there.
                }
            }
        } finally {
            stream.close()
        }
        val second = AndroidKeyStoreHistoryFileCipher.decryptingStream(ByteArrayInputStream(tampered))
        val singleByte = ByteArray(1)
        assertThrows(AEADBadTagException::class.java) {
            while (second.read(singleByte, 0, 1) >= 0) {
                // Drain until doFinal verifies the tag.
            }
        }
        second.close()
        assertThrows(IOException::class.java) { second.read(singleByte, 0, 1) }
        assertEquals(0, second.read(singleByte, 0, 0))
    }

    @Test
    fun `history cipher rejects corrupt magic header and truncated legacy payload`() {
        val badVersion = byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), 7) +
            ByteArray(EncryptedFileFormat.MIN_BYTES)
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreHistoryFileCipher.decrypt(badVersion)
        }
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreHistoryFileCipher.decrypt(ByteArray(EncryptedFileFormat.IV_BYTES))
        }
    }

    @Test
    fun `history cipher falls back to legacy format after current tag mismatch`() {
        AndroidKeyStoreHistoryFileCipher.encrypt("seed".toByteArray(Charsets.UTF_8))
        val key = secretKey("trainchat_history")
        // IV starts with TCF + version 2, so current-format parsing picks the
        // wrong IV/AAD and fails; the legacy no-AAD path decrypts it.
        val colliding = rawGcmWithIv(key, magicIv, "magic collision".toByteArray(Charsets.UTF_8))

        assertTrue(EncryptedFileFormat.isCurrent(colliding))
        assertEquals("magic collision", AndroidKeyStoreHistoryFileCipher.decrypt(colliding).toString(Charsets.UTF_8))
    }

    @Test
    fun `history cipher resetKey clears cached key and new ciphertext is not readable with old bytes`() {
        val sealed = AndroidKeyStoreHistoryFileCipher.encrypt("before reset".toByteArray(Charsets.UTF_8))
        AndroidKeyStoreHistoryFileCipher.resetKey()
        val after = AndroidKeyStoreHistoryFileCipher.encrypt("after reset".toByteArray(Charsets.UTF_8))

        assertEquals("after reset", AndroidKeyStoreHistoryFileCipher.decrypt(after).toString(Charsets.UTF_8))
        assertThrows(AEADBadTagException::class.java) { AndroidKeyStoreHistoryFileCipher.decrypt(sealed) }
    }

    @Test
    fun `room history cipher round trips current format and loads existing key`() {
        val key = secretKey("trainchat_room_history")
        val plain = "room list".toByteArray(Charsets.UTF_8)
        val sealed = AndroidKeyStoreCipher.encrypt(plain)

        assertTrue(EncryptedFileFormat.isCurrent(sealed))
        assertFalse(AndroidKeyStoreCipher.needsRewrite(sealed))
        assertEquals("room list", AndroidKeyStoreCipher.decrypt(sealed).toString(Charsets.UTF_8))
        assertEquals(key, secretKey("trainchat_room_history"))
    }

    @Test
    fun `chat history room history and install token keep separate keystore purposes`() {
        val chatPayload = "chat history".toByteArray(Charsets.UTF_8)
        val chatCiphertext = AndroidKeyStoreHistoryFileCipher.encrypt(chatPayload)
        val roomCiphertext = AndroidKeyStoreCipher.encrypt("room list".toByteArray(Charsets.UTF_8))
        val tokenKey = secretKey("trainchat_install_token")
        InstallTokenCipher.setKeySourceForTesting { tokenKey }
        try {
            val wrappedToken = InstallTokenCipher.encrypt("0123456789abcdef0123456789abcdef")
            assertEquals("0123456789abcdef0123456789abcdef", InstallTokenCipher.decrypt(wrappedToken))

            assertThrows(AEADBadTagException::class.java) { AndroidKeyStoreCipher.decrypt(chatCiphertext) }
            assertThrows(AEADBadTagException::class.java) { AndroidKeyStoreHistoryFileCipher.decrypt(roomCiphertext) }
            assertThrows(AEADBadTagException::class.java) {
                AndroidKeyStoreHistoryFileCipher.decrypt(
                    Base64.decode(wrappedToken.removePrefix("v1:"), Base64.NO_WRAP),
                )
            }
        } finally {
            InstallTokenCipher.setKeySourceForTesting(null)
        }
    }

    @Test
    fun `room history cipher decrypts TC1 legacy format and reports rewrite needed`() {
        AndroidKeyStoreCipher.encrypt("seed".toByteArray(Charsets.UTF_8))
        val key = secretKey("trainchat_room_history")
        val legacyAad = "trainchat/room-history/v1".toByteArray(Charsets.US_ASCII)
        val tc1 = "TC1".toByteArray(Charsets.US_ASCII) + rawGcm(key, "tc1 payload".toByteArray(Charsets.UTF_8), legacyAad)

        assertTrue(AndroidKeyStoreCipher.needsRewrite(tc1))
        assertEquals("tc1 payload", AndroidKeyStoreCipher.decrypt(tc1).toString(Charsets.UTF_8))
    }

    @Test
    fun `room history cipher rejects truncated TC1 and truncated raw legacy files`() {
        val shortTc1 = "TC1".toByteArray(Charsets.US_ASCII) + ByteArray(8)
        assertThrows(CiphertextCorruptedException::class.java) { AndroidKeyStoreCipher.decrypt(shortTc1) }
        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreCipher.decrypt(ByteArray(EncryptedFileFormat.IV_BYTES))
        }
    }

    @Test
    fun `room history cipher decrypts raw legacy format without AAD`() {
        AndroidKeyStoreCipher.encrypt("seed".toByteArray(Charsets.UTF_8))
        val key = secretKey("trainchat_room_history")
        val raw = rawGcm(key, "raw 2.3.2 payload".toByteArray(Charsets.UTF_8))

        assertTrue(AndroidKeyStoreCipher.needsRewrite(raw))
        assertEquals("raw 2.3.2 payload", AndroidKeyStoreCipher.decrypt(raw).toString(Charsets.UTF_8))
    }

    @Test
    fun `room history cipher rejects unknown magic version and short non magic prefix`() {
        val badVersion = EncryptedFileFormat.wrap(ByteArray(EncryptedFileFormat.IV_BYTES), ByteArray(32))
            .copyOf().also { it[3] = 7 }
        assertThrows(CiphertextCorruptedException::class.java) { AndroidKeyStoreCipher.decrypt(badVersion) }

        val badTc1 = "TC1".toByteArray(Charsets.US_ASCII) + ByteArray(40)
        assertThrows(AEADBadTagException::class.java) { AndroidKeyStoreCipher.decrypt(badTc1) }

        assertThrows(CiphertextCorruptedException::class.java) {
            AndroidKeyStoreCipher.decrypt("TC".toByteArray(Charsets.US_ASCII))
        }
        assertThrows(AEADBadTagException::class.java) {
            AndroidKeyStoreCipher.decrypt("TC2".toByteArray(Charsets.US_ASCII) + ByteArray(20))
        }
    }

    @Test
    fun `room history cipher current tag mismatch falls back to legacy attempts`() {
        AndroidKeyStoreCipher.encrypt("seed".toByteArray(Charsets.UTF_8))
        val key = secretKey("trainchat_room_history")
        val colliding = rawGcmWithIv(key, magicIv, "fallback".toByteArray(Charsets.UTF_8))

        assertTrue(EncryptedFileFormat.isCurrent(colliding))
        assertEquals("fallback", AndroidKeyStoreCipher.decrypt(colliding).toString(Charsets.UTF_8))
    }

    @Test
    fun `room history cipher resetKey forces fresh key on next encrypt`() {
        val sealed = AndroidKeyStoreCipher.encrypt("before".toByteArray(Charsets.UTF_8))
        AndroidKeyStoreCipher.resetKey()
        val after = AndroidKeyStoreCipher.encrypt("after".toByteArray(Charsets.UTF_8))

        assertEquals("after", AndroidKeyStoreCipher.decrypt(after).toString(Charsets.UTF_8))
        assertThrows(AEADBadTagException::class.java) { AndroidKeyStoreCipher.decrypt(sealed) }
    }

    companion object {
        private var provider: Provider? = null

        @BeforeClass
        @JvmStatic
        fun installProvider() {
            provider = FakeAndroidKeyStoreProvider()
            Security.insertProviderAt(provider, 1)
        }

        @AfterClass
        @JvmStatic
        fun removeProvider() {
            provider?.let { Security.removeProvider(it.name) }
            provider = null
            FakeAndroidKeyStore.entries.clear()
        }
    }

    class FakeAndroidKeyStoreProvider : Provider("AndroidKeyStore", 1.0, "Test AndroidKeyStore") {
        init {
            put("KeyStore.AndroidKeyStore", FakeKeyStoreSpi::class.java.name)
            put("KeyGenerator.AES", FakeKeyGeneratorSpi::class.java.name)
        }
    }

    object FakeAndroidKeyStore {
        val entries = LinkedHashMap<String, SecretKey>()
        var lastSpec: KeyGenParameterSpec? = null
    }

    /** Minimal in-memory AndroidKeyStore SPI; keys are 256-bit AES SecretKeySpecs usable by SunJCE. */
    class FakeKeyStoreSpi : KeyStoreSpi() {
        override fun engineGetKey(alias: String, password: CharArray?): Key? = FakeAndroidKeyStore.entries[alias]

        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCreationDate(alias: String): java.util.Date? {
            val known = alias in FakeAndroidKeyStore.entries
            return if (known) java.util.Date(0L) else null
        }

        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray, chain: Array<Certificate>) {
            FakeAndroidKeyStore.entries[alias] = key as? SecretKey ?: throw KeyStoreException("not a secret key")
        }

        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<Certificate>) {
            FakeAndroidKeyStore.entries[alias] = SecretKeySpec(key, "AES")
        }

        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = Unit
        override fun engineDeleteEntry(alias: String) {
            FakeAndroidKeyStore.entries.remove(alias)
        }

        override fun engineAliases(): Enumeration<String> = java.util.Collections.enumeration(FakeAndroidKeyStore.entries.keys)

        override fun engineContainsAlias(alias: String): Boolean = alias in FakeAndroidKeyStore.entries
        override fun engineSize(): Int = FakeAndroidKeyStore.entries.size
        override fun engineIsKeyEntry(alias: String): Boolean = alias in FakeAndroidKeyStore.entries
        override fun engineIsCertificateEntry(alias: String): Boolean = false
        override fun engineGetCertificateAlias(cert: Certificate): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit

        override fun engineGetEntry(alias: String, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? {
            val key = FakeAndroidKeyStore.entries[alias] ?: return null
            return KeyStore.SecretKeyEntry(key)
        }
    }

    class FakeKeyGeneratorSpi : javax.crypto.KeyGeneratorSpi() {
        private var spec: KeyGenParameterSpec? = null

        override fun engineInit(random: SecureRandom) {
            spec = null
        }

        override fun engineInit(keysize: Int, random: SecureRandom) {
            require(keysize == 256) { "unexpected key size $keysize" }
        }

        @Throws(InvalidAlgorithmParameterException::class)
        override fun engineInit(params: AlgorithmParameterSpec, random: SecureRandom) {
            spec = params as? KeyGenParameterSpec ?: throw InvalidAlgorithmParameterException("unsupported spec")
            FakeAndroidKeyStore.lastSpec = spec
        }

        override fun engineGenerateKey(): SecretKey {
            val active = spec ?: throw IllegalStateException("KeyGenParameterSpec required")
            val bytes = ByteArray(active.keySize / 8).also { SecureRandom().nextBytes(it) }
            val key = SecretKeySpec(bytes, "AES")
            FakeAndroidKeyStore.entries[active.keystoreAlias] = key
            return key
        }
    }
}
