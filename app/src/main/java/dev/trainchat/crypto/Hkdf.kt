package dev.trainchat.crypto

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * HKDF (RFC 5869) на HMAC-SHA256.
 *
 * Используется для вывода сессионных ключей из общего секрета ECDH.
 * Реализация проверена официальными тест-векторами RFC в `HkdfTest`.
 */
object Hkdf {

    const val HASH_SIZE: Int = 32
    private const val MAX_OUTPUT: Int = 255 * HASH_SIZE

    fun extract(salt: ByteArray, inputKeyMaterial: ByteArray): ByteArray {
        // RFC 5869: пустая соль трактуется как HashLen нулевых байт.
        val effectiveSalt = if (salt.isEmpty()) ByteArray(HASH_SIZE) else salt
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(effectiveSalt, "HmacSHA256"))
        return mac.doFinal(inputKeyMaterial)
    }

    fun expand(pseudoRandomKey: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..MAX_OUTPUT) { "недопустимая длина: $length" }

        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pseudoRandomKey, "HmacSHA256"))

        val output = ByteArray(length)
        var block = ByteArray(0)
        var offset = 0
        var counter = 1

        while (offset < length) {
            mac.update(block)
            mac.update(info)
            mac.update(counter.toByte())
            block = mac.doFinal()

            val chunk = minOf(block.size, length - offset)
            block.copyInto(output, offset, 0, chunk)
            offset += chunk
            counter++
        }
        return output
    }
}
