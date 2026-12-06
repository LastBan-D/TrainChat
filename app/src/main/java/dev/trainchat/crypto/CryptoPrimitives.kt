package dev.trainchat.crypto

import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Криптографические примитивы на стандартном JCA Android — без внешних
 * библиотек и без конфликта с BouncyCastle, который уже есть в системе.
 *
 * - P-256 (secp256r1) для ECDH;
 * - AES-256-GCM для кадров;
 * - HMAC-SHA256 для аутентификации рукопожатия.
 */
object CryptoPrimitives {

    private const val CURVE = "secp256r1"
    private const val AEAD_TAG_BITS = 128

    private val secureRandom = SecureRandom()

    fun generateEphemeralKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(CURVE), secureRandom)
        return generator.generateKeyPair()
    }

    fun sharedSecret(privateKey: PrivateKey, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(privateKey)
        agreement.doPhase(peerPublicKey, true)
        return agreement.generateSecret()
    }

    /**
     * Публичный ключ в «сыром» виде: `0x04 || X(32) || Y(32)`.
     *
     * Не используем X.509: кодировки и их разбор отличаются между прошивками,
     * а 65 фиксированных байт одинаковы везде и заодно валидируются при сборке
     * ключа на другой стороне.
     */
    fun encodePublicPoint(key: ECPublicKey): ByteArray {
        val x = key.w.affineX.toFixed32()
        val y = key.w.affineY.toFixed32()
        return ByteArray(65).apply {
            this[0] = 4
            x.copyInto(this, 1)
            y.copyInto(this, 33)
        }
    }

    fun decodePublicPoint(bytes: ByteArray, params: ECParameterSpec): PublicKey {
        require(bytes.size == 65 && bytes[0] == 4.toByte()) {
            "некорректная точка EC: ${bytes.size} байт"
        }
        val x = BigInteger(1, bytes.copyOfRange(1, 33))
        val y = BigInteger(1, bytes.copyOfRange(33, 65))
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        return java.security.KeyFactory.getInstance("EC").generatePublic(spec)
    }

    fun paramsOf(privateKey: PrivateKey): ECParameterSpec =
        (privateKey as ECPrivateKey).params

    private fun BigInteger.toFixed32(): ByteArray {
        val raw = toByteArray()
        return when {
            raw.size == 32 -> raw
            raw.size == 33 && raw[0] == 0.toByte() -> raw.copyOfRange(1, 33)
            raw.size < 32 -> ByteArray(32 - raw.size) + raw
            else -> raw.copyOfRange(raw.size - 32, raw.size)
        }
    }

    fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(AEAD_TAG_BITS, nonce))
        return cipher.doFinal(plaintext)
    }

    /** @throws javax.crypto.AEADBadTagException если кадр подменён или ключ не тот. */
    fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(AEAD_TAG_BITS, nonce))
        return cipher.doFinal(ciphertext)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    /** 12-байтный nonce: 4 нуля + счётчик BE64. Счётчик уникален в каждом направлении. */
    fun nonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        var value = counter
        for (index in 11 downTo 4) {
            nonce[index] = (value and 0xFF).toByte()
            value = value ushr 8
        }
        return nonce
    }
}
