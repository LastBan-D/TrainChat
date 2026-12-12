package dev.trainchat.crypto

import javax.crypto.AEADBadTagException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CryptoPrimitivesTest {

    @Test
    fun `ecdh produces the same shared secret on both sides`() {
        val alice = CryptoPrimitives.generateEphemeralKeyPair()
        val bob = CryptoPrimitives.generateEphemeralKeyPair()

        val fromAlice = CryptoPrimitives.sharedSecret(alice.private, bob.public)
        val fromBob = CryptoPrimitives.sharedSecret(bob.private, alice.public)

        assertArrayEquals(fromAlice, fromBob)
    }

    @Test
    fun `aes gcm round trip`() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = CryptoPrimitives.nonce(0)
        val plaintext = "проверка".toByteArray()

        val ciphertext = CryptoPrimitives.aesGcmEncrypt(key, nonce, plaintext)
        val restored = CryptoPrimitives.aesGcmDecrypt(key, nonce, ciphertext)

        assertArrayEquals(plaintext, restored)
    }

    @Test
    fun `aes gcm rejects tampered frame`() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = CryptoPrimitives.nonce(1)
        val ciphertext = CryptoPrimitives.aesGcmEncrypt(key, nonce, "данные".toByteArray())
        ciphertext[0] = (ciphertext[0].toInt() xor 0x01).toByte()

        assertThrows(AEADBadTagException::class.java) {
            CryptoPrimitives.aesGcmDecrypt(key, nonce, ciphertext)
        }
    }

    @Test
    fun `nonce is big endian counter`() {
        val nonce = CryptoPrimitives.nonce(0x0102030405060708)

        assertArrayEquals(
            byteArrayOf(0, 0, 0, 0, 1, 2, 3, 4, 5, 6, 7, 8),
            nonce,
        )
    }
}
