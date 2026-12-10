package dev.trainchat.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.trainchat.chat.ChatMessage
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface MessageStore {
    /** @return историю только этой комнаты; для чужой комнаты — пусто. */
    fun load(roomId: String): List<ChatMessage>
    fun save(roomId: String, messages: List<ChatMessage>)
    fun clear()
}

/** Формат файла истории: комната + сообщения. */
@kotlinx.serialization.Serializable
internal data class StoredHistory(
    val roomId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
)

private val historyJson = Json { ignoreUnknownKeys = true }

/** Сериализация истории в байты: вынесено из [EncryptedMessageStore] ради тестов скоупинга. */
internal fun encodeHistory(roomId: String, messages: List<ChatMessage>): ByteArray =
    historyJson.encodeToString(StoredHistory(roomId = roomId, messages = messages))
        .toByteArray(Charsets.UTF_8)

/**
 * Возвращает сообщения, только если файл принадлежит [roomId].
 * Старый формат 2.3.1 (просто список) и битые данные дают пустую историю.
 */
internal fun decodeHistory(roomId: String, plain: ByteArray): List<ChatMessage> = runCatching {
    val stored = historyJson.decodeFromString<StoredHistory>(plain.toString(Charsets.UTF_8))
    if (stored.roomId == roomId) stored.messages else emptyList()
}.getOrDefault(emptyList())

/**
 * История чата в зашифрованном файле.
 *
 * Ключ AES-256 живёт в Android Keystore и не покидает устройство.
 * Файл: `[12 байт IV][AES-GCM шифротекст]`, внутри — [StoredHistory].
 *
 * История принадлежит одной комнате: при входе в другую комнату файл
 * перезаписывается. Файлы версии 2.3.1 (просто список сообщений) не
 * привязываются ни к какой комнате и не показываются — неизвестно, кому
 * они принадлежали.
 *
 * Room + SQLCipher дал бы то же самое ценой нативной библиотеки и кодогенерации;
 * для личного приложения выбран более простой и предсказуемый вариант.
 */
class EncryptedMessageStore(context: Context) : MessageStore {

    private val file = File(context.filesDir, "history.enc")

    override fun load(roomId: String): List<ChatMessage> = runCatching {
        if (!file.exists()) return emptyList()
        val bytes = file.readBytes()
        if (bytes.size <= 12) return emptyList()

        val nonce = bytes.copyOfRange(0, 12)
        val payload = bytes.copyOfRange(12, bytes.size)

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, nonce))
        val plain = cipher.doFinal(payload)

        // Формат 2.3.2+; старый список сообщений комнате не принадлежит.
        decodeHistory(roomId, plain)
    }.getOrDefault(emptyList())

    override fun save(roomId: String, messages: List<ChatMessage>) {
        try {
            val plain = encodeHistory(roomId, messages)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.doFinal(plain)
            val bytes = cipher.iv + encrypted

            // Пишем во временный файл и переименовываем: обрыв записи
            // не должен оставить битую историю.
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(bytes)
            if (!tmp.renameTo(file)) {
                file.writeBytes(bytes)
                tmp.delete()
            }
        } catch (_: Exception) {
            // история не должна ронять приложение при ошибке записи
        }
    }

    override fun clear() {
        try {
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
        } catch (_: Exception) {
            // файл мог уже отсутствовать
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "trainchat_history"
    }
}
