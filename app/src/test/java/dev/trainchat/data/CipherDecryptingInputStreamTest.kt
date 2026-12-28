package dev.trainchat.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CipherDecryptingInputStreamTest {
    @Test
    fun `streams multi-buffer plaintext and verifies tag at eof`() {
        val key = newKey()
        val plain = ByteArray(96 * 1024) { index -> (index * 31 + 7).toByte() }
        val (iv, ciphertext) = encrypt(key, plain)
        val cipher = decryptCipher(key, iv)
        val decrypted = CipherDecryptingInputStream(ByteArrayInputStream(ciphertext), cipher).use { it.readBytes() }
        assertArrayEquals(plain, decrypted)

        val tampered = ciphertext.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        val failing = CipherDecryptingInputStream(ByteArrayInputStream(tampered), decryptCipher(key, iv))
        failing.use {
            assertThrows(AEADBadTagException::class.java) { it.readBytes() }
            assertThrows(AEADBadTagException::class.java) { it.read() }
        }

        val truncated = ciphertext.copyOf(ciphertext.size - 1)
        val short = CipherDecryptingInputStream(ByteArrayInputStream(truncated), decryptCipher(key, iv))
        assertThrows(AEADBadTagException::class.java) {
            short.use { it.readBytes() }
        }
    }

    @Test
    fun `single byte reads advance across buffers`() {
        val key = newKey()
        val plain = ByteArray(40_000) { index -> index.toByte() }
        val (iv, ciphertext) = encrypt(key, plain)
        val stream = CipherDecryptingInputStream(ByteArrayInputStream(ciphertext), decryptCipher(key, iv))
        val output = ByteArrayOutputStream()
        stream.use {
            while (true) {
                val byte = it.read()
                if (byte < 0) break
                output.write(byte)
            }
        }
        assertArrayEquals(plain, output.toByteArray())
    }

    @Test
    fun `empty plaintext zero length reads and tiny input slices reach eof cleanly`() {
        val key = newKey()
        val (emptyIv, emptyCiphertext) = encrypt(key, ByteArray(0))
        val emptyStream = CipherDecryptingInputStream(ByteArrayInputStream(emptyCiphertext), decryptCipher(key, emptyIv))
        assertEquals(0, emptyStream.read(ByteArray(4), 0, 0))
        assertEquals(-1, emptyStream.read())
        emptyStream.close()
        emptyStream.close()

        val plain = ByteArray(72) { (it * 17).toByte() }
        val (iv, ciphertext) = encrypt(key, plain)
        val oneByteAtATime = object : InputStream() {
            private var zeroReadReturned = false
            private val delegate = ByteArrayInputStream(ciphertext)
            override fun read(): Int = delegate.read()
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                if (!zeroReadReturned) {
                    zeroReadReturned = true
                    return 0
                }
                return delegate.read(target, offset, minOf(length, 1))
            }
        }
        val decrypted = CipherDecryptingInputStream(oneByteAtATime, decryptCipher(key, iv)).use { it.readBytes() }
        assertArrayEquals(plain, decrypted)
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun encrypt(key: SecretKey, plain: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        return iv to cipher.doFinal(plain)
    }

    private fun decryptCipher(key: SecretKey, iv: ByteArray): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
    }
}
