package dev.trainchat.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageStore
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.ChatMessage
import java.io.File
import java.io.IOException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray

/** Формат файла истории: комната + сообщения. */
@kotlinx.serialization.Serializable
internal data class StoredHistory(
    val roomId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val schemaVersion: Int = CURRENT_HISTORY_SCHEMA,
)

internal const val CURRENT_HISTORY_SCHEMA = 1

private class UnsupportedHistorySchemaException(val version: Int) : Exception("unknown chat history schema: $version")

private val historyJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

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
    if (stored.schemaVersion != CURRENT_HISTORY_SCHEMA) return@runCatching HistoryLoad.Unsupported(stored.schemaVersion)
    if (stored.roomId == roomId) HistoryLoad.Loaded(stored.messages) else HistoryLoad.Empty
}.getOrDefault(HistoryLoad.Empty)

/**
 * Байтовый уровень чтения: отделён от Android Keystore ради тестов.
 *
 * [HistoryLoad.Error] — только если не удалось прочитать файл или
 * расшифровать его. Короткий файл и мусор после расшифровки — [HistoryLoad.Empty].
 * Этот преобразователь также используют тесты формата.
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
    if (bytes.size < EncryptedFileFormat.LEGACY_MIN_BYTES) return HistoryLoad.Empty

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
 * Шифрование файла истории чата (`history-<room-hash>.enc`).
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
 * В production история каждой комнаты хранится в отдельном файле с именем,
 * полученным из SHA-256 roomId. Старый `history.enc` переносится лениво при
 * первом открытии соответствующей комнаты и удаляется только после успешной
 * атомарной записи нового файла. Файлы версии 2.3.1 (просто список сообщений) не
 * привязываются ни к какой комнате и не показываются — неизвестно, кому
 * они принадлежали; продовый путь уводит такой файл в карантин как
 * нерасшифруемый, но не удаляет ключ.
 *
 * При ошибке чтения снимки сохраняются до восстановления или явной очистки.

 * @param file legacy-файл истории; в проде — `history.enc` в filesDir.
 * @param cipher выделен, чтобы тесты подменяли Android Keystore.
 * @param rename шов для renameTo: на разных ФС он ведёт себя по-разному.
 * @param readBytes шов для чтения: тесты подменяют сбой ввода-вывода.
 * @param writer атомарная запись (tmp + fsync + rename); по умолчанию
 *   использует тот же шов [rename].
 */
class EncryptedMessageStore internal constructor(
    private val file: File,
    private val cipher: HistoryFileCipher = AndroidKeyStoreHistoryFileCipher,
    rename: (File, File) -> Boolean = AtomicFileWriter.Companion::atomicReplace,
    private val readBytes: () -> ByteArray = { file.readBytes() },
    private val writer: AtomicFileWriter = AtomicFileWriter(rename = rename),
    private val roomDirectory: File? = null,
) : MessageStore {

    /** Production stores use one encrypted file per room and migrate the old history.enc lazily. */
    constructor(context: Context) : this(
        file = File(context.filesDir, "history.enc"),
        roomDirectory = File(context.filesDir, "chat-history"),
    )

    override fun load(roomId: String): List<ChatMessage> = when (val result = loadOutcome(roomId)) {
        is HistoryLoad.Loaded -> result.messages
        else -> emptyList()
    }

    private data class Snapshot(val history: StoredHistory, val rewrite: Boolean)

    private val lostKeyRooms = mutableSetOf<String>()
    private val failedRooms = mutableSetOf<String>()

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Keystore и файловый слой могут вернуть разные типы ошибок.
    override fun loadOutcome(roomId: String): HistoryLoad {
        val destination = roomFile(roomId)
        val legacySource = roomDirectory?.let { legacy ->
            if (destination == file || hasRecoverableCopy(destination)) null else file.takeIf(::hasRecoverableCopy)
        }
        val source = legacySource ?: destination
        val sourceWriter = if (source == file) writer else AtomicFileWriter(rename = AtomicFileWriter.Companion::atomicReplace)
        return try {
            val snapshot = sourceWriter.readRecoverable(source) { candidate ->
                readSnapshot(if (candidate == source && source == file) readBytes() else candidate.readBytes())
            }
            failedRooms.remove(roomId)
            lostKeyRooms.remove(roomId)
            if (snapshot == null || snapshot.history.roomId != roomId) {
                HistoryLoad.Empty
            } else {
                val mustMigrate = legacySource != null || snapshot.rewrite
                val saved = !mustMigrate || saveTo(roomId, snapshot.history.messages, destination)
                if (legacySource != null && saved) writer.clear(file)
                HistoryLoad.Loaded(snapshot.history.messages, migrationPending = !saved)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (error.isLostKey()) lostKeyRooms.add(roomId)
            failedRooms.add(roomId)
            DiagnosticsLog.add("история: не удалось прочитать файл (${error.javaClass.simpleName})")
            generateSequence(error as Throwable?) { it.cause }
                .filterIsInstance<UnsupportedHistorySchemaException>()
                .firstOrNull()
                ?.let { HistoryLoad.Unsupported(it.version) }
                ?: HistoryLoad.Error
        }
    }

    @Suppress("ThrowsCount")
    private fun readSnapshot(bytes: ByteArray): Snapshot {
        if (bytes.size < EncryptedFileFormat.LEGACY_MIN_BYTES) throw CiphertextCorruptedException("обрезанный файл истории")
        val plain = cipher.decrypt(bytes).toString(Charsets.UTF_8)
        val history = try {
            historyJson.decodeFromString<StoredHistory>(plain)
        } catch (_: SerializationException) {
            // История 2.3.1 хранится массивом без привязки к комнате.
            val legacy = try {
                historyJson.parseToJsonElement(plain) is JsonArray
            } catch (_: SerializationException) {
                false
            }
            if (!legacy) throw CiphertextCorruptedException("неверный формат истории")
            StoredHistory()
        }
        if (history.schemaVersion != CURRENT_HISTORY_SCHEMA) {
            throw UnsupportedHistorySchemaException(history.schemaVersion)
        }
        return Snapshot(history, cipher.needsRewrite(bytes))
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Преобразуем ошибки записи и Keystore в явный результат.
    override fun save(roomId: String, messages: List<ChatMessage>): Boolean =
        saveTo(roomId, messages, roomFile(roomId))

    @Suppress("TooGenericExceptionCaught") // Ошибка Keystore/шифрования и атомарной записи должна стать результатом save=false.
    private fun saveTo(roomId: String, messages: List<ChatMessage>, target: File): Boolean {
        if (roomId in failedRooms) return false
        return try {
            val bytes = cipher.encrypt(encodeHistory(roomId, messages))
            val targetWriter = if (target == file) writer else AtomicFileWriter(rename = AtomicFileWriter.Companion::atomicReplace)
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IOException("не удалось создать каталог истории")
                }
            }
            targetWriter.writeAtomic(target, bytes).also { saved ->
                if (!saved) logSaveFailure(roomId, IOException("не удалось заменить ${target.name}"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logSaveFailure(roomId, error)
            false
        }
    }

    @Synchronized
    override fun clear(): Boolean {
        val roomFiles = roomDirectory?.listFiles().orEmpty()
            .mapNotNull { child -> ROOM_HISTORY_ARTIFACT.matchEntire(child.name)?.groupValues?.get(1) }
            .distinct()
            .map { baseName -> File(roomDirectory, baseName) }
        if (roomFiles.any { target -> !AtomicFileWriter().clear(target) }) return false
        if (!writer.clear(file)) return false
        if (lostKeyRooms.isNotEmpty()) {
            cipher.resetKey()
        }
        lostKeyRooms.clear()
        failedRooms.clear()
        return true
    }

    private fun roomFile(roomId: String): File {
        val directory = roomDirectory ?: return file
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(roomId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "history-$digest.enc")
    }

    private fun hasRecoverableCopy(target: File): Boolean = target.exists() ||
        File(target.parentFile, target.name + ".tmp").exists() ||
        File(target.parentFile, target.name + ".tmp.write").exists()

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
        val ROOM_HISTORY_ARTIFACT = Regex("""(history-[0-9a-f]{64}\.enc)(?:\.tmp(?:\.write)?|\.bak)?""")
        const val SAVE_ERROR_LOG_INTERVAL_MS = 60_000L
        val LOG_LOCK = Any()

        @Volatile
        var lastSaveErrorLogAt = 0L

        @Volatile
        var suppressedSaveErrors = 0
    }
}
