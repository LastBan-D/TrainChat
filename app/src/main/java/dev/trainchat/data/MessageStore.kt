package dev.trainchat.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.trainchat.chat.ChatMessage
import dev.trainchat.diag.DiagnosticsLog
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Результат чтения истории: важно отличать «пусто» от «не прочитали».
 *
 * [Error] — только настоящий сбой чтения, доступа к ключу или расшифровки:
 * в этом случае файл нельзя перезаписывать, иначе ошибочное чтение
 * превращается в потерю данных. Старый формат, мусор и короткий файл — это
 * [Empty]: данных текущей комнаты там заведомо нет.
 */
sealed interface HistoryLoad {
    data class Loaded(val messages: List<ChatMessage>) : HistoryLoad
    /** Файла нет, он пуст, не разобрался или принадлежит другой комнате. */
    data object Empty : HistoryLoad
    /** Чтение/дешифрование не удались: файл трогать нельзя. */
    data object Error : HistoryLoad
}

interface MessageStore {
    /** @return историю только этой комнаты; для чужой комнаты — пусто. */
    fun load(roomId: String): List<ChatMessage>

    /**
     * Аккуратное чтение с различением пустой комнаты и ошибки.
     * Реализации по умолчанию достаточно для тестовых in-memory сторов.
     */
    fun loadOutcome(roomId: String): HistoryLoad = try {
        val messages = load(roomId)
        if (messages.isEmpty()) HistoryLoad.Empty else HistoryLoad.Loaded(messages)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        HistoryLoad.Error
    }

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
 * Разбор расшифрованного файла. Один путь для продакшна и тестов.
 *
 * Старый формат 2.3.1 (просто список сообщений), мусор и файл без roomId
 * дают [HistoryLoad.Empty]: они не принадлежат никакой комнате. Настоящая
 * ошибка чтения/ключа сюда не попадает — её обрабатывает [EncryptedMessageStore].
 */
internal fun parseHistory(roomId: String, plain: ByteArray): HistoryLoad = runCatching {
    val stored = historyJson.decodeFromString<StoredHistory>(plain.toString(Charsets.UTF_8))
    if (stored.roomId == roomId) HistoryLoad.Loaded(stored.messages) else HistoryLoad.Empty
}.getOrDefault(HistoryLoad.Empty)

/**
 * Байтовый уровень чтения: отделён от Android Keystore ради тестов.
 *
 * [HistoryLoad.Error] — только если не удалось прочитать файл или
 * расшифровать его. Короткий файл и мусор после расшифровки — [HistoryLoad.Empty].
 */
internal fun readHistory(
    roomId: String,
    readBytes: () -> ByteArray,
    decrypt: (ByteArray) -> ByteArray,
): HistoryLoad {
    val bytes = try {
        readBytes()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return HistoryLoad.Error
    }
    if (bytes.size <= 12) return HistoryLoad.Empty

    val plain = try {
        decrypt(bytes)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        return HistoryLoad.Error
    }
    return parseHistory(roomId, plain)
}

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

    /** Keystore-загрузка — дорогая операция; ключ кэшируется на процесс. */
    @Volatile
    private var cachedKey: SecretKey? = null

    override fun load(roomId: String): List<ChatMessage> = when (val result = loadOutcome(roomId)) {
        is HistoryLoad.Loaded -> result.messages
        else -> emptyList()
    }

    /**
     * A7: пустая комната и ошибка чтения — разные вещи. При [HistoryLoad.Error]
     * вызывающий обязан оставить файл в покое, иначе битая история затирается.
     */
    override fun loadOutcome(roomId: String): HistoryLoad {
        if (!file.exists()) return HistoryLoad.Empty
        return readHistory(
            roomId = roomId,
            readBytes = { file.readBytes() },
            decrypt = { bytes ->
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key(),
                    GCMParameterSpec(128, bytes.copyOfRange(0, 12)),
                )
                cipher.doFinal(bytes.copyOfRange(12, bytes.size))
            },
        )
    }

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
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) {
                    file.writeBytes(bytes)
                }
            } finally {
                // Не оставляем зашифрованный «мусор» после сбоя записи.
                tmp.delete()
            }
        } catch (e: Exception) {
            logSaveFailure(roomId, e)
        }
    }

    override fun clear() {
        try {
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
            File(file.parentFile, "${file.name}.bak").delete()
        } catch (_: Exception) {
            // файл мог уже отсутствовать
        }
    }

    /**
     * Троттлинг: сбой записи может повторяться каждые 3 секунды, и без
     * ограничения диагностика разрастается до тысяч одинаковых строк.
     */
    private fun logSaveFailure(roomId: String, e: Exception) {
        val now = System.currentTimeMillis()
        synchronized(LOG_LOCK) {
            if (now - lastSaveErrorLogAt < SAVE_ERROR_LOG_INTERVAL_MS) {
                suppressedSaveErrors++
                return
            }
            val suppressed = if (suppressedSaveErrors > 0) {
                " (подавлено повторов: $suppressedSaveErrors)"
            } else {
                ""
            }
            DiagnosticsLog.add(
                "история: не удалось сохранить комнату $roomId " +
                    "(${e.javaClass.simpleName}: ${e.message})$suppressed",
            )
            lastSaveErrorLogAt = now
            suppressedSaveErrors = 0
        }
    }

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey ?: loadKey().also { cachedKey = it }
        }
    }

    private fun loadKey(): SecretKey {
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
        const val SAVE_ERROR_LOG_INTERVAL_MS = 60_000L
        val LOG_LOCK = Any()

        @Volatile
        var lastSaveErrorLogAt = 0L

        @Volatile
        var suppressedSaveErrors = 0
    }
}
