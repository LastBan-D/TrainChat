package dev.trainchat.data

import android.security.keystore.KeyPermanentlyInvalidatedException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.IllegalBlockSizeException

/**
 * Единый контейнер зашифрованных файлов TrainChat.
 *
 * Лежит поверх AES-256-GCM (ключ в Android Keystore):
 *
 * ```
 * [ magic "TCF" 3 байта ][ version 1 байт ][ IV 12 байт ][ ciphertext + tag 16 ]
 * ```
 *
 * AAD — `trainchat/file/v2/<context>`. Контекст привязывает шифротекст к типу
 * файла: `chat-history` для `history.enc` и `room-history` для
 * `room_history.enc`. Так тег одного файла нельзя перепутать с другим GCM-
 * сообщением на том же ключе, а старый формат без AAD однозначно отличается
 * по отсутствию magic.
 *
 * Версия проверяется при чтении: неизвестная версия — повреждение контейнера,
 * а не «попробуем как получится».
 */
internal object EncryptedFileFormat {

    private val MAGIC = byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte())

    /** v2 for legacy history and room lists. v3 authenticates the logical path of each chat artifact. */
    const val VERSION: Int = 2
    const val ARTIFACT_VERSION: Int = 3

    const val IV_BYTES: Int = 12
    const val TAG_BYTES: Int = 16
    const val HEADER_BYTES: Int = 4

    /** Нижние границы контейнеров без magic и с текущим заголовком. */
    const val LEGACY_MIN_BYTES: Int = IV_BYTES + TAG_BYTES
    const val MIN_BYTES: Int = HEADER_BYTES + LEGACY_MIN_BYTES

    /** Контекст AAD для истории чата одной комнаты. */
    const val CHAT_HISTORY: String = "chat-history"

    /** Контекст AAD для списка комнат и последней сессии. */
    const val ROOM_HISTORY: String = "room-history"

    fun aad(context: String): ByteArray = "trainchat/file/v2/$context".toByteArray(Charsets.UTF_8)

    fun wrap(iv: ByteArray, ciphertext: ByteArray, version: Int = VERSION): ByteArray {
        require(iv.size == IV_BYTES) { "IV должен быть $IV_BYTES байт" }
        return MAGIC + byteArrayOf(version.toByte()) + iv + ciphertext
    }

    /** Первые три байта совпали с magic — формат наш, даже если версия чужая. */
    fun hasMagic(bytes: ByteArray): Boolean = bytes.size >= MAGIC.size &&
        bytes[0] == MAGIC[0] &&
        bytes[1] == MAGIC[1] &&
        bytes[2] == MAGIC[2]

    fun isCurrent(bytes: ByteArray): Boolean = hasMagic(bytes) && bytes.size >= HEADER_BYTES && version(bytes) == VERSION

    fun isArtifact(bytes: ByteArray): Boolean = hasMagic(bytes) && bytes.size >= HEADER_BYTES && version(bytes) == ARTIFACT_VERSION

    fun artifactAad(path: String): ByteArray = "trainchat/file/v$ARTIFACT_VERSION/$CHAT_HISTORY/$path".toByteArray(Charsets.UTF_8)

    /** Validates the current container header without copying the ciphertext body. */
    @Suppress("ThrowsCount")
    fun validateCurrentHeader(bytes: ByteArray) {
        if (!hasMagic(bytes)) throw CiphertextCorruptedException("нет magic-заголовка")
        if (bytes.size < HEADER_BYTES) throw CiphertextCorruptedException("файл обрезан")
        val version = version(bytes)
        if (version != VERSION) {
            throw CiphertextCorruptedException("неизвестная версия файла: $version")
        }
        if (bytes.size < MIN_BYTES) throw CiphertextCorruptedException("файл обрезан")
    }

    /** Разбор заголовка текущего формата: IV и шифротекст. */
    fun parseCurrent(bytes: ByteArray): Body {
        validateCurrentHeader(bytes)
        return Body(
            iv = bytes.copyOfRange(HEADER_BYTES, HEADER_BYTES + IV_BYTES),
            ciphertext = bytes.copyOfRange(HEADER_BYTES + IV_BYTES, bytes.size),
        )
    }

    private fun version(bytes: ByteArray): Int = bytes[3].toInt() and 0xFF

    data class Body(val iv: ByteArray, val ciphertext: ByteArray)
}

/** Файл имеет наш заголовок, но разобрать его нельзя — это повреждение. */
internal class CiphertextCorruptedException(message: String) : Exception(message)

/**
 * Повреждение шифротекста, а не сбой чтения/Keystore: файл можно уводить
 * в карантин, ключ при этом исправен.
 */
internal fun Throwable.isCorruptCiphertext(): Boolean = generateSequence(this) { it.cause }.any {
    it is AEADBadTagException ||
        it is BadPaddingException ||
        it is IllegalBlockSizeException ||
        it is CiphertextCorruptedException
}

/** Ключ больше не подходит: после карантина его нужно пересоздать. */
internal fun Throwable.isLostKey(): Boolean = generateSequence(this) { it.cause }.any {
    it is KeyPermanentlyInvalidatedException || it is UnrecoverableKeyException
}
