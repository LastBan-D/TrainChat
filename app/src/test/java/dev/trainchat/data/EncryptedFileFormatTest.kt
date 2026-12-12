package dev.trainchat.data

import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.IllegalBlockSizeException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Байтовый контракт контейнера: magic, версия, IV и AAD. */
class EncryptedFileFormatTest {

    private val iv = ByteArray(EncryptedFileFormat.IV_BYTES) { it.toByte() }
    private val ciphertext = ByteArray(16) { (it + 1).toByte() }

    @Test
    fun `wrap and parse roundtrip`() {
        val bytes = EncryptedFileFormat.wrap(iv, ciphertext)

        assertTrue(EncryptedFileFormat.hasMagic(bytes))
        assertTrue(EncryptedFileFormat.isCurrent(bytes))
        val body = EncryptedFileFormat.parseCurrent(bytes)
        assertArrayEquals(iv, body.iv)
        assertArrayEquals(ciphertext, body.ciphertext)
    }

    @Test
    fun `legacy bytes without magic are not current`() {
        val legacy = ByteArray(40) { 7 }

        assertFalse(EncryptedFileFormat.hasMagic(legacy))
        assertFalse(EncryptedFileFormat.isCurrent(legacy))
    }

    @Test
    fun `unknown version is a damaged container not a legacy file`() {
        val bytes = EncryptedFileFormat.wrap(iv, ciphertext)
        bytes[3] = 9

        assertTrue(EncryptedFileFormat.hasMagic(bytes))
        assertFalse(EncryptedFileFormat.isCurrent(bytes))
        assertThrows(CiphertextCorruptedException::class.java) {
            EncryptedFileFormat.parseCurrent(bytes)
        }
    }

    @Test
    fun `truncated container is damaged`() {
        val bytes = EncryptedFileFormat.wrap(iv, ciphertext).copyOf(10)

        assertThrows(CiphertextCorruptedException::class.java) {
            EncryptedFileFormat.parseCurrent(bytes)
        }
    }

    @Test
    fun `aad differs for every file type`() {
        val chat = EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY)
        val rooms = EncryptedFileFormat.aad(EncryptedFileFormat.ROOM_HISTORY)

        assertEquals("trainchat/file/v2/chat-history", chat.toString(Charsets.UTF_8))
        assertEquals("trainchat/file/v2/room-history", rooms.toString(Charsets.UTF_8))
        assertFalse(chat.contentEquals(rooms))
    }

    @Test
    fun `corruption classification includes tag and padding failures`() {
        assertTrue(AEADBadTagException("tag").isCorruptCiphertext())
        assertTrue(BadPaddingException("pad").isCorruptCiphertext())
        assertTrue(IllegalBlockSizeException("size").isCorruptCiphertext())
        assertTrue(CiphertextCorruptedException("version").isCorruptCiphertext())
        assertFalse(IllegalStateException("keystore busy").isCorruptCiphertext())
        assertFalse(java.io.IOException("disk").isCorruptCiphertext())
    }

    @Test
    fun `lost key classification`() {
        assertTrue(
            java.security.UnrecoverableKeyException("lost").isLostKey(),
        )
        assertFalse(IllegalStateException("keystore busy").isLostKey())
    }
}
