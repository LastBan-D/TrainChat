package dev.trainchat.crypto

import java.nio.ByteBuffer

/**
 * Рукопожатие: PSK-аутентифицированный обмен эфемерными ключами ECDH.
 *
 * ```
 * Guest → Host: INIT    [версия][длина][ephPubGuest][tag1]
 * Host → Guest: RESPONSE[версия][длина][ephPubHost ][tag2]
 * ```
 *
 * `tag1 = HMAC(PSK, "tc1-init"  || ephPubGuest)`
 * `tag2 = HMAC(PSK, "tc1-resp"  || ephPubGuest || ephPubHost)`
 *
 * Эфемерные ключи дают forward secrecy, PSK из QR-кода защищает от MITM:
 * без него подделать тег невозможно.
 */
object Handshake {

    const val VERSION: Byte = 1
    private const val TAG_SIZE = 16
    private const val HEADER_SIZE = 4

    val INIT_LABEL: ByteArray = "tc1-init".toByteArray()
    val RESPONSE_LABEL: ByteArray = "tc1-resp".toByteArray()

    enum class Kind(val code: Byte) { INIT(1), RESPONSE(2), FAIL(3) }

    data class Frame(val kind: Kind, val publicKey: ByteArray, val tag: ByteArray)

    fun init(publicKey: ByteArray, psk: ByteArray): ByteArray = build(Kind.INIT, publicKey, tag(psk, INIT_LABEL, publicKey))

    fun response(
        publicKey: ByteArray,
        psk: ByteArray,
        peerPublicKey: ByteArray,
    ): ByteArray = build(Kind.RESPONSE, publicKey, tag(psk, RESPONSE_LABEL, peerPublicKey + publicKey))

    /**
     * Явный отказ до закрытия сокета: без него гость видит только EOF и не
     * может отличить неверный ключ от сетевого обрыва. EOF он повторит,
     * а этот кадр — нет.
     */
    fun fail(): ByteArray = build(Kind.FAIL, ByteArray(1), ByteArray(TAG_SIZE))

    fun parse(frame: ByteArray): Frame {
        require(frame.size > HEADER_SIZE + TAG_SIZE) { "кадр рукопожатия слишком короткий" }

        val buffer = ByteBuffer.wrap(frame)
        val version = buffer.get()
        require(version == VERSION) { "неподдерживаемая версия рукопожатия: $version" }

        val kindCode = buffer.get()
        val kind = Kind.entries.firstOrNull { it.code == kindCode }
            ?: throw IllegalArgumentException("неизвестный тип кадра рукопожатия")

        val keyLength = buffer.short.toInt() and 0xFFFF
        require(keyLength in 1..(frame.size - HEADER_SIZE - TAG_SIZE)) { "некорректная длина ключа" }

        val publicKey = ByteArray(keyLength)
        buffer.get(publicKey)
        val tag = ByteArray(TAG_SIZE)
        buffer.get(tag)

        return Frame(kind = kind, publicKey = publicKey, tag = tag)
    }

    fun verify(psk: ByteArray, label: ByteArray, data: ByteArray, tag: ByteArray): Boolean {
        val expected = tag(psk, label, data)
        return java.security.MessageDigest.isEqual(expected, tag)
    }

    private fun build(kind: Kind, publicKey: ByteArray, tag: ByteArray): ByteArray {
        val buffer = ByteBuffer.allocate(HEADER_SIZE + publicKey.size + TAG_SIZE)
        buffer.put(VERSION)
        buffer.put(kind.code)
        buffer.putShort(publicKey.size.toShort())
        buffer.put(publicKey)
        buffer.put(tag)
        return buffer.array()
    }

    private fun tag(
        psk: ByteArray,
        label: ByteArray,
        data: ByteArray,
    ): ByteArray = CryptoPrimitives.hmacSha256(psk, label + data).copyOf(TAG_SIZE)
}
