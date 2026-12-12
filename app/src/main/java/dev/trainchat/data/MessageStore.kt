package dev.trainchat.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.trainchat.chat.ChatMessage
import dev.trainchat.diag.DiagnosticsLog
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Результат чтения истории: важно отличать «пусто» от «не прочитали».
 *
 * [Error] — настоящий сбой чтения, который не удалось устранить: в этом
 * случае файл нельзя перезаписывать, иначе ошибочное чтение превращается
 * в потерю данных. Битый шифротекст — не ошибка: он уходит в карантин
 * (.bak) и даёт [Empty], чтобы запись продолжилась. Старый формат, мусор
 * и короткий файл — тоже [Empty]: данных текущей комнаты там заведомо нет.
 */
sealed interface HistoryLoad {
    data class Loaded(val messages: List<ChatMessage>) : HistoryLoad

    /** Файла нет, он пуст, не разобрался, ушёл в карантин или чужой комнаты. */
    data object Empty : HistoryLoad

    /** Чтение не удалось или карантин не удался: файл трогать нельзя. */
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
internal fun encodeHistory(roomId: String, messages: List<ChatMessage>): ByteArray = historyJson.encodeToString(StoredHistory(roomId = roomId, messages = messages))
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

/** Минимальный размер зашифрованного файла: 12 байт IV + 16 байт тега GCM. */
private const val MIN_ENCRYPTED_BYTES = 28

/**
 * Байтовый уровень чтения: отделён от Android Keystore ради тестов.
 *
 * [HistoryLoad.Error] — только если не удалось прочитать файл или
 * расшифровать его. Короткий файл и мусор после расшифровки — [HistoryLoad.Empty].
 * Продовый путь передаёт сю же обработчики ошибок, чтобы не было второй
 * реализации чтения с другой семантикой (см. [EncryptedMessageStore.loadOutcome]).
 */
internal fun readHistory(
    roomId: String,
    readBytes: () -> ByteArray,
    decrypt: (ByteArray) -> ByteArray,
    onReadError: (Throwable) -> HistoryLoad = { HistoryLoad.Error },
    onDecryptError: (Throwable) -> HistoryLoad = { HistoryLoad.Error },
    onLoaded: (raw: ByteArray, messages: List<ChatMessage>) -> Unit = { _, _ -> },
): HistoryLoad {
    val bytes = try {
        readBytes()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return onReadError(e)
    }
    if (bytes.size < MIN_ENCRYPTED_BYTES) return HistoryLoad.Empty

    val plain = try {
        decrypt(bytes)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        return onDecryptError(e)
    }
    val parsed = parseHistory(roomId, plain)
    if (parsed is HistoryLoad.Loaded) onLoaded(bytes, parsed.messages)
    return parsed
}

/**
 * Шифрование файла истории чата (`history.enc`).
 *
 * Интерфейс нужен unit-тестам: Android Keystore в JVM недоступен,
 * поэтому продовый код использует [AndroidKeyStoreHistoryFileCipher],
 * а тесты — фейк (по образцу [RoomHistoryCipher]).
 */
internal interface HistoryFileCipher {

    /** @return контейнер `[TCF][version][IV][GCM]` с AAD. */
    fun encrypt(plain: ByteArray): ByteArray

    fun decrypt(bytes: ByteArray): ByteArray

    /**
     * true — файл записан старым форматом (IV + шифротекст без AAD/magic).
     * После успешного чтения его нужно переписать в текущий формат.
     */
    fun needsRewrite(bytes: ByteArray): Boolean = false

    /**
     * Расшифровка не удалась (битый файл или отозванный ключ): сбросить
     * кэш ключа, чтобы Keystore отдал или создал его заново.
     */
    fun resetKey()
}

/** AES-256-GCM, ключ в Android Keystore; наружу не выходит. */
internal object AndroidKeyStoreHistoryFileCipher : HistoryFileCipher {

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY))
        return EncryptedFileFormat.wrap(cipher.iv, cipher.doFinal(plain))
    }

    override fun decrypt(bytes: ByteArray): ByteArray {
        if (EncryptedFileFormat.isCurrent(bytes)) {
            try {
                val body = EncryptedFileFormat.parseCurrent(bytes)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key(),
                    GCMParameterSpec(128, body.iv),
                )
                cipher.updateAAD(EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY))
                return cipher.doFinal(body.ciphertext)
            } catch (badTag: AEADBadTagException) {
                // Совпадение первых байт с заголовком у легаси-файла — редкая,
                // но возможная случайность. Пробуем старый формат ниже.
            }
        } else if (EncryptedFileFormat.hasMagic(bytes)) {
            // Заголовок наш, а версия/длина не сходятся: это повреждение,
            // а не легаси. parseCurrent бросит CiphertextCorruptedException.
            EncryptedFileFormat.parseCurrent(bytes)
        }
        // Легаси 2.3.x: [IV 12][шифротекст+тег] без AAD. Читаем, чтобы не
        // потерять историю при обновлении; store перепишет файл сразу после.
        if (bytes.size <= EncryptedFileFormat.IV_BYTES) {
            throw CiphertextCorruptedException("файл истории обрезан")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, bytes.copyOfRange(0, EncryptedFileFormat.IV_BYTES)),
        )
        return cipher.doFinal(bytes.copyOfRange(EncryptedFileFormat.IV_BYTES, bytes.size))
    }

    override fun needsRewrite(bytes: ByteArray): Boolean = !EncryptedFileFormat.isCurrent(bytes)

    override fun resetKey() {
        // Как в RoomHistoryCipher: чистим и кэш, и саму запись Keystore —
        // иначе негодный ключ просто загрузится обратно при следующем save.
        cachedKey = null
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        }
    }

    /** Keystore-загрузка — дорогая операция; ключ кэшируется на процесс. */
    @Volatile
    private var cachedKey: SecretKey? = null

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

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "trainchat_history"
}

/**
 * История чата в зашифрованном файле.
 *
 * Ключ AES-256 живёт в Android Keystore и не покидает устройство
 * (см. [AndroidKeyStoreHistoryFileCipher]).
 * Файл: `[TCF][version][IV 12][AES-GCM шифротекст+тег]` с AAD
 * `trainchat/file/v2/chat-history`, внутри — [StoredHistory].
 * Файлы 2.3.x читаются легаси-веткой и сразу переписываются в новый формат.
 *
 * История принадлежит одной комнате: при входе в другую комнату файл
 * перезаписывается. Файлы версии 2.3.1 (просто список сообщений) не
 * привязываются ни к какой комнате и не показываются — неизвестно, кому
 * они принадлежали; продовый путь уводит такой файл в карантин как
 * нерасшифруемый, но не удаляет ключ.
 *
 * Битый файл уходит в карантин (`history.enc.bak`): одна повреждённая
 * запись не должна навсегда отключить сохранение (см. [loadOutcome]).
 *
 * Room + SQLCipher дал бы то же самое ценой нативной библиотеки и кодогенерации;
 * для личного приложения выбран более простой и предсказуемый вариант.
 *
 * @param file файл истории; в проде — `history.enc` в filesDir.
 * @param cipher выделен, чтобы тесты подменяли Android Keystore.
 * @param rename шов для renameTo: на разных ФС он ведёт себя по-разному.
 * @param readBytes шов для чтения: тесты подменяют сбой ввода-вывода.
 * @param writer атомарная запись (tmp + fsync + rename); по умолчанию
 *   использует тот же шов [rename].
 */
class EncryptedMessageStore internal constructor(
    private val file: File,
    private val cipher: HistoryFileCipher = AndroidKeyStoreHistoryFileCipher,
    private val rename: (File, File) -> Boolean = { from, to -> from.renameTo(to) },
    private val readBytes: () -> ByteArray = { file.readBytes() },
    private val writer: AtomicFileWriter = AtomicFileWriter(rename = rename),
) : MessageStore {

    constructor(context: Context) : this(File(context.filesDir, "history.enc"))

    override fun load(roomId: String): List<ChatMessage> = when (val result = loadOutcome(roomId)) {
        is HistoryLoad.Loaded -> result.messages
        else -> emptyList()
    }

    /**
     * A7: пустая комната и ошибка чтения — разные вещи. При [HistoryLoad.Error]
     * вызывающий обязан оставить файл в покое, иначе битая история затирается.
     *
     * Сбой чтения — [HistoryLoad.Error] без единой правки файла: он может
     * прочитаться позже. Сбой расшифровки — битый файл или негодный ключ:
     * файл уходит в карантин (.bak) и возвращается [HistoryLoad.Empty], чтобы
     * запись продолжилась; без карантина одна битая запись навсегда
     * отключила бы сохранение. Если карантин не удался — [HistoryLoad.Error]:
     * неизвестное состояние нельзя перезаписывать поверх.
     */
    override fun loadOutcome(roomId: String): HistoryLoad {
        if (!file.exists()) return HistoryLoad.Empty
        return readHistory(
            roomId = roomId,
            readBytes = { readBytes() },
            decrypt = { bytes -> cipher.decrypt(bytes) },
            onReadError = { e ->
                // Сбой чтения: файл не трогаем — возможно, прочитается позже.
                DiagnosticsLog.add("история: не удалось прочитать ${file.name}: ${e.message}")
                HistoryLoad.Error
            },
            onDecryptError = { e -> decryptFailure(e) },
            onLoaded = { raw, messages ->
                // Легаси-файл прочитан: сразу переписываем его в формат с
                // magic/версией/AAD, иначе он останется без защиты формата.
                if (cipher.needsRewrite(raw)) {
                    DiagnosticsLog.add("история: старый формат файла, переписываем")
                    save(roomId, messages)
                }
            },
        )
    }

    /**
     * Расшифровка упала. Как и в `RoomHistoryRepository.handleCryptoFailure`:
     * повреждение данных (`AEADBadTagException`, наследник `BadPaddingException`)
     * и негодный ключ (`KeyPermanentlyInvalidatedException`,
     * `UnrecoverableKeyException`) уводят файл в карантин. Транзиентные сбои
     * Keystore, OOM и прочее — «не прочитали», файл валиден и не трогается.
     *
     * Ключ сбрасываем ТОЛЬКО при его негодности: при битом теге ключ исправен,
     * и его удаление сделало бы `.bak` нерасшифруемым.
     */
    private fun decryptFailure(error: Throwable): HistoryLoad {
        val damaged = error.isCorruptCiphertext()
        val keyLost = error.isLostKey()
        if (!damaged && !keyLost) {
            DiagnosticsLog.add(
                "история: сбой расшифровки (${error.javaClass.simpleName}) — файл не трогаем",
            )
            return HistoryLoad.Error
        }
        return quarantine(error, resetKey = keyLost)
    }

    /**
     * Карантин файла: переименовать в .bak и вернуть [HistoryLoad.Empty],
     * чтобы запись продолжилась. При [resetKey] (негодный ключ) сбрасываем
     * и его — иначе негодный ключ загрузится обратно при следующем save.
     * При простом повреждении данных ключ не трогаем: `.bak` должен остаться
     * расшифруемым.
     *
     * Старый .bak удаляется: там тоже нечитаемые байты. Если переименовать
     * не удалось — [HistoryLoad.Error]: файл нельзя трогать, иначе
     * неизвестное состояние перезапишется поверх.
     */
    private fun quarantine(decryptError: Throwable, resetKey: Boolean): HistoryLoad {
        val backup = File(file.parentFile, "${file.name}.bak")
        val moved = try {
            if (backup.exists()) backup.delete()
            rename(file, backup)
        } catch (_: Exception) {
            false
        }
        if (!moved) {
            DiagnosticsLog.add(
                "история: расшифровка не удалась (${decryptError.javaClass.simpleName}), " +
                    "карантин не удался — файл не трогаем",
            )
            return HistoryLoad.Error
        }
        if (resetKey) cipher.resetKey()
        DiagnosticsLog.add(
            "история: расшифровка не удалась (${decryptError.javaClass.simpleName}), " +
                "файл в карантине ${backup.name}",
        )
        return HistoryLoad.Empty
    }

    override fun save(roomId: String, messages: List<ChatMessage>) {
        try {
            val plain = encodeHistory(roomId, messages)
            val bytes = cipher.encrypt(plain)

            // Атомарная замена: tmp + fsync + rename. Прямой записи в
            // основной файл нет — обрыв не оставит битую историю.
            if (!writer.writeAtomic(file, bytes)) {
                logSaveFailure(roomId, IOException("не удалось заменить ${file.name}"))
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

    private companion object {
        const val SAVE_ERROR_LOG_INTERVAL_MS = 60_000L
        val LOG_LOCK = Any()

        @Volatile
        var lastSaveErrorLogAt = 0L

        @Volatile
        var suppressedSaveErrors = 0
    }
}
