package dev.trainchat.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageScanCursor
import dev.trainchat.chat.MessageScanPage
import dev.trainchat.chat.PagedMessageStore
import dev.trainchat.chat.PendingChanges
import dev.trainchat.chat.PendingDeleteIntent
import dev.trainchat.chat.PendingDeleteStore
import dev.trainchat.chat.StoredUnreadMetadata
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.hasIncompleteImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.GeneralSecurityException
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

@kotlinx.serialization.Serializable
internal data class StoredPendingHistory(
    val roomId: String? = null,
    val messages: List<ChatMessage> = emptyList(),
    val deletedIds: List<String> = emptyList(),
    val markAllRead: Boolean = false,
    /** Absent in overlays written before read boundaries were recorded (legacy boolean overlay). */
    val readIds: List<String>? = null,
)

@kotlinx.serialization.Serializable
private data class StoredPendingDeleteIntent(
    val roomId: String,
    val messageId: String,
    val recipientKey: String,
    val signingRoomId: String,
    val schemaVersion: Int = 1,
)

@kotlinx.serialization.Serializable
internal data class DiscardedMessages(val roomId: String, val ids: Set<String>)

internal fun historyRoomDigest(roomId: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(roomId.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

internal const val CURRENT_HISTORY_SCHEMA = 1

private class UnsupportedHistorySchemaException(val version: Int) : Exception("unknown chat history schema: $version")

private val historyJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/** Сериализация истории в байты: вынесено из [EncryptedMessageStore] ради тестов скоупинга. */
internal fun encodeHistory(
    roomId: String,
    messages: List<ChatMessage>,
): ByteArray = historyJson.encodeToString(StoredHistory(roomId = roomId, messages = messages))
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
    val bytes = runCatching { readBytes() }.getOrElse { cause ->
        if (cause is CancellationException || cause is Error) throw cause
        return onReadError(cause)
    }
    if (bytes.size < EncryptedFileFormat.LEGACY_MIN_BYTES) return HistoryLoad.Empty

    val plain = runCatching { decrypt(bytes) }.getOrElse { cause ->
        if (cause is CancellationException || cause is Error) throw cause
        return onDecryptError(cause)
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

    // In-memory test ciphers only implement the original byte-array operations.
    fun encryptArtifact(path: String, plain: ByteArray): ByteArray = encrypt(plain)

    fun decryptArtifact(path: String, bytes: ByteArray): ByteArray = decrypt(bytes)

    /**
     * Streaming decrypt for bounded migration. Default keeps byte-array test ciphers working;
     * the production Keystore cipher decrypts chunks and verifies the GCM tag at EOF.
     */
    fun decryptingStream(input: InputStream): InputStream = ByteArrayInputStream(decrypt(input.readBytes()))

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

/**
 * AES-256-GCM for chat history and bounded artifacts. Its key is distinct from room history
 * and install tokens; artifact AAD also binds each encrypted file to its relative path.
 */
internal object AndroidKeyStoreHistoryFileCipher : HistoryFileCipher {

    override fun encryptArtifact(path: String, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(EncryptedFileFormat.artifactAad(path))
        return EncryptedFileFormat.wrap(cipher.iv, cipher.doFinal(plain), EncryptedFileFormat.ARTIFACT_VERSION)
    }

    override fun decryptArtifact(path: String, bytes: ByteArray): ByteArray {
        // Released v2 files remain readable until rewritten. Never retry a v3 tag failure as legacy.
        if (!EncryptedFileFormat.isArtifact(bytes)) return decrypt(bytes)
        if (bytes.size < EncryptedFileFormat.MIN_BYTES) throw CiphertextCorruptedException("truncated chat artifact")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val header = EncryptedFileFormat.HEADER_BYTES
        val offset = header + EncryptedFileFormat.IV_BYTES
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, header, EncryptedFileFormat.IV_BYTES))
        cipher.updateAAD(EncryptedFileFormat.artifactAad(path))
        return cipher.doFinal(bytes, offset, bytes.size - offset)
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY))
        return EncryptedFileFormat.wrap(cipher.iv, cipher.doFinal(plain))
    }

    override fun decrypt(bytes: ByteArray): ByteArray {
        if (EncryptedFileFormat.isCurrent(bytes)) {
            try {
                EncryptedFileFormat.validateCurrentHeader(bytes)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key(),
                    GCMParameterSpec(128, bytes, EncryptedFileFormat.HEADER_BYTES, EncryptedFileFormat.IV_BYTES),
                )
                cipher.updateAAD(EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY))
                val offset = EncryptedFileFormat.HEADER_BYTES + EncryptedFileFormat.IV_BYTES
                return cipher.doFinal(bytes, offset, bytes.size - offset)
            } catch (_: AEADBadTagException) {
                // Совпадение первых байт с заголовком у легаси-файла — редкая,
                // но возможная случайность. Пробуем старый формат ниже.
            }
        } else if (EncryptedFileFormat.hasMagic(bytes)) {
            // Заголовок наш, а версия/длина не сходятся: это повреждение,
            // а не легаси. parseCurrent бросит CiphertextCorruptedException.
            EncryptedFileFormat.validateCurrentHeader(bytes)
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
            GCMParameterSpec(128, bytes, 0, EncryptedFileFormat.IV_BYTES),
        )
        return cipher.doFinal(bytes, EncryptedFileFormat.IV_BYTES, bytes.size - EncryptedFileFormat.IV_BYTES)
    }

    @Suppress("ThrowsCount")
    override fun decryptingStream(input: InputStream): InputStream {
        val header = ByteArray(EncryptedFileFormat.HEADER_BYTES)
        val headerRead = readUpTo(input, header, EncryptedFileFormat.HEADER_BYTES)
        if (headerRead < 4) throw CiphertextCorruptedException("файл истории обрезан")
        val hasMagic = header[0] == 'T'.code.toByte() && header[1] == 'C'.code.toByte() && header[2] == 'F'.code.toByte()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        if (hasMagic) {
            val version = header[3].toInt() and 0xFF
            if (version != EncryptedFileFormat.VERSION) {
                throw CiphertextCorruptedException("неизвестная версия файла: $version")
            }
            val iv = ByteArray(EncryptedFileFormat.IV_BYTES)
            if (readUpTo(input, iv, iv.size) < iv.size) throw CiphertextCorruptedException("файл обрезан")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            cipher.updateAAD(EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY))
        } else {
            val iv = ByteArray(EncryptedFileFormat.IV_BYTES)
            header.copyInto(iv, endIndex = minOf(headerRead, iv.size))
            val remaining = iv.size - minOf(headerRead, iv.size)
            if (remaining > 0 && readUpTo(input, iv, iv.size, offset = iv.size - remaining) < remaining) {
                throw CiphertextCorruptedException("файл истории обрезан")
            }
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        }
        return CipherDecryptingInputStream(input, cipher)
    }

    private fun readUpTo(input: InputStream, target: ByteArray, size: Int, offset: Int = 0): Int {
        var total = 0
        while (offset + total < size) {
            val read = input.read(target, offset + total, size - offset - total)
            if (read < 0) break
            total += read
        }
        return total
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
 * Authentication-checked decrypting stream. [Cipher.doFinal] runs only after the encrypted input
 * reaches EOF. Callers must consume the entire stream before committing parsed data.
 */
internal class CipherDecryptingInputStream(
    private val input: InputStream,
    private val cipher: Cipher,
) : InputStream() {
    private val inputBuffer = ByteArray(32 * 1024)
    private var output = ByteArray(0)
    private var outputOffset = 0
    private var finished = false
    private var terminalError: GeneralSecurityException? = null
    private var closed = false

    override fun read(): Int {
        val single = ByteArray(1)
        val read = read(single, 0, 1)
        return if (read <= 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (closed) throw IOException("stream closed")
        terminalError?.let { throw it }
        while (true) {
            if (outputOffset < output.size) {
                val count = minOf(length, output.size - outputOffset)
                System.arraycopy(output, outputOffset, target, offset, count)
                outputOffset += count
                return count
            }
            if (finished) return -1
            val read = input.read(inputBuffer)
            if (read < 0) {
                output = finishDecryption()
                finished = true
                outputOffset = 0
                if (output.isEmpty()) return -1
            } else if (read > 0) {
                val decrypted = cipher.update(inputBuffer, 0, read)
                if (decrypted != null && decrypted.isNotEmpty()) {
                    output = decrypted
                    outputOffset = 0
                }
            }
        }
    }

    private fun finishDecryption(): ByteArray = try {
        cipher.doFinal()
    } catch (error: GeneralSecurityException) {
        terminalError = error
        throw error
    }

    override fun close() {
        if (closed) return
        closed = true
        input.close()
    }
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
@Suppress("TooManyFunctions") // File and index responsibilities are staged for extraction under section 6.1.
class EncryptedMessageStore internal constructor(
    private val file: File,
    private val cipher: HistoryFileCipher = AndroidKeyStoreHistoryFileCipher,
    rename: (File, File) -> Boolean = AtomicFileWriter.Companion::atomicReplace,
    private val readBytes: () -> ByteArray = { file.readBytes() },
    private val writer: AtomicFileWriter = AtomicFileWriter(rename = rename),
    private val roomDirectory: File? = null,
    /** Шов для моделирования отказа перечисления каталога: null означает ошибку IO. */
    private val listFiles: (File) -> Array<File>? = { directory -> directory.listFiles() },
    /** Шов регрессии гонки: вызывается, когда staging уже виден перечислению. */
    private val onStagingCreated: (File) -> Unit = {},
    private val logClockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) : PagedMessageStore,
    StoredUnreadMetadata,
    PendingDeleteStore {

    /** Production stores use one encrypted file per room and migrate the old history.enc lazily. */
    constructor(context: Context) : this(
        file = File(context.filesDir, "history.enc"),
        roomDirectory = File(context.filesDir, "chat-history"),
    )

    private val bounded: BoundedRoomStore? = roomDirectory?.let { directory ->
        BoundedRoomStore(
            root = directory,
            legacyFile = file,
            cipher = cipher,
            legacyWriter = writer,
            renameDirectory = { from, to -> rename(from, to) },
            listFiles = listFiles,
            onStagingCreated = onStagingCreated,
        )
    }

    override val supportsPaging: Boolean get() = bounded != null

    override fun load(roomId: String): List<ChatMessage> = when (val result = loadOutcome(roomId)) {
        is HistoryLoad.Loaded -> result.messages
        else -> emptyList()
    }

    private data class Snapshot(val history: StoredHistory, val rewrite: Boolean)

    private val lostKeyRooms = mutableSetOf<String>()
    private val failedRooms = mutableSetOf<String>()
    private val discarded = DiscardedMessageStore(roomDirectory ?: file.absoluteFile.parentFile, cipher)
    private val pendingDeleteWriter = AtomicFileWriter(rename = AtomicFileWriter.Companion::atomicReplace)

    @Synchronized
    override fun wasDiscarded(roomId: String, id: String): Boolean? = discarded.contains(roomId, id)

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Storage provider failures are reported through the outbox result.
    override fun rememberPendingDelete(intent: PendingDeleteIntent): Boolean = try {
        require(intent.roomId.isNotBlank() && intent.messageId.isNotBlank())
        require(intent.recipientKey.isNotBlank() && intent.signingRoomId.isNotBlank())
        val target = pendingDeleteFile(intent.roomId, intent.messageId)
        readPendingDelete(target)?.let { existing ->
            return existing == intent
        }
        val directory = target.parentFile ?: return false
        if (!directory.isDirectory && !directory.mkdirs()) return false
        val stored = StoredPendingDeleteIntent(
            roomId = intent.roomId,
            messageId = intent.messageId,
            recipientKey = intent.recipientKey,
            signingRoomId = intent.signingRoomId,
        )
        val plain = historyJson.encodeToString(stored).toByteArray(Charsets.UTF_8)
        val bytes = cipher.encryptArtifact(target.name, plain)
        pendingDeleteWriter.writeAtomic(target, bytes)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        DiagnosticsLog.add("история: не удалось сохранить очередь удаления (${error.javaClass.simpleName})")
        false
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Storage provider failures are reported through the outbox result.
    override fun pendingDeleteIntents(): List<PendingDeleteIntent>? = try {
        val directory = roomDirectory ?: file.absoluteFile.parentFile ?: return emptyList()
        if (!directory.exists()) return emptyList()
        val children = listFiles(directory) ?: return null
        val names = children.mapNotNull { child ->
            PENDING_DELETE_ARTIFACT.matchEntire(child.name)?.groupValues?.get(1)
        }.distinct()
        val valid = names.mapNotNull { name ->
            try {
                readPendingDelete(File(directory, name))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticsLog.add("история: пропущена повреждённая запись удаления (${error.javaClass.simpleName})")
                null
            }
        }
        valid.takeUnless { names.isNotEmpty() && it.isEmpty() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        DiagnosticsLog.add("история: не удалось прочитать очередь удаления (${error.javaClass.simpleName})")
        null
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Storage provider failures are reported through the outbox result.
    override fun hasPendingDelete(roomId: String, messageId: String): Boolean? = try {
        readPendingDelete(pendingDeleteFile(roomId, messageId)) != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        DiagnosticsLog.add("история: статус удаления неизвестен (${error.javaClass.simpleName})")
        null
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Storage provider failures are reported through the outbox result.
    override fun completePendingDelete(intent: PendingDeleteIntent): Boolean = try {
        val target = pendingDeleteFile(intent.roomId, intent.messageId)
        val existing = readPendingDelete(target) ?: return true
        if (existing != intent) return false
        pendingDeleteWriter.clear(target)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        DiagnosticsLog.add("история: не удалось подтвердить удаление (${error.javaClass.simpleName})")
        false
    }

    private fun readPendingDelete(target: File): PendingDeleteIntent? = pendingDeleteWriter.readRecoverable(target) { candidate ->
        val plain = cipher.decryptArtifact(target.name, candidate.readBytes()).toString(Charsets.UTF_8)
        val stored = try {
            historyJson.decodeFromString<StoredPendingDeleteIntent>(plain)
        } catch (_: SerializationException) {
            throw CiphertextCorruptedException("invalid pending delete intent")
        }
        if (stored.schemaVersion != 1 ||
            target != pendingDeleteFile(stored.roomId, stored.messageId)
        ) {
            throw CiphertextCorruptedException("pending delete intent belongs to another record")
        }
        PendingDeleteIntent(stored.roomId, stored.messageId, stored.recipientKey, stored.signingRoomId)
    }

    private fun pendingDeleteFile(roomId: String, messageId: String): File {
        val directory = roomDirectory ?: file.absoluteFile.parentFile ?: file.absoluteFile
        return File(
            directory,
            "delete-intent-${historyRoomDigest(roomId)}-${historyRoomDigest(messageId)}.enc",
        )
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Keystore и файловый слой могут вернуть разные типы ошибок.
    override fun loadOutcome(roomId: String): HistoryLoad {
        bounded?.let { store ->
            return guardedHistory(roomId) { store.loadAll(roomId) }
        }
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
    @Suppress("TooGenericExceptionCaught")
    override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
        bounded?.let { store ->
            if (roomId in failedRooms) return false
            return try {
                store.replaceAll(roomId, messages).also { saved ->
                    if (!saved) logSaveFailure(IOException("bounded room commit failed"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logSaveFailure(error)
                false
            }
        }
        return saveTo(roomId, messages, roomFile(roomId))
    }

    @Synchronized
    override fun openRoom(roomId: String, limit: Int): HistoryLoad {
        val store = bounded ?: return loadOutcome(roomId)
        return guardedHistory(roomId) { store.openLatest(roomId, limit) }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
        val store = bounded ?: return HistoryLoad.Empty
        return guardedPage { store.loadOlder(roomId, beforeCursor, limit) }
    }

    @Synchronized
    override fun loadRelative(roomId: String, anchorId: String, limit: Int, newer: Boolean): HistoryLoad {
        val store = bounded ?: return HistoryLoad.Empty
        return guardedPage(newer = newer) { store.loadRelative(roomId, anchorId, limit, newer) }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun guardedPage(newer: Boolean = false, load: () -> HistoryLoad): HistoryLoad = try {
        load()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        val page = if (newer) "следующую страницу" else "предыдущую страницу"
        DiagnosticsLog.add("история: не удалось прочитать $page (${error.javaClass.simpleName})")
        generateSequence(error as Throwable?) { it.cause }
            .filterIsInstance<UnsupportedRoomHistoryException>()
            .firstOrNull()
            ?.let { HistoryLoad.Unsupported(it.version) }
            ?: HistoryLoad.Error
    }

    @Synchronized
    override fun findById(roomId: String, id: String): ChatMessage? = lookup(roomId, id).getOrNull()

    @Synchronized
    override fun lookup(roomId: String, id: String): Result<ChatMessage?> {
        if (roomId in failedRooms) return Result.failure(java.io.IOException("Room unavailable"))
        return runCatching {
            val store = bounded
            if (store != null) store.findById(roomId, id) else load(roomId).firstOrNull { it.id == id }
        }.onFailure { error ->
            if (error !is Exception || error is CancellationException) throw error
            DiagnosticsLog.add("история: ошибка поиска записи (${error.javaClass.simpleName})")
        }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
        val store = bounded
        if (store == null) {
            return saveSnapshotMutation(roomId) { current ->
                val byId = current.withIndex().associate { (index, message) -> message.id to index }.toMutableMap()
                val merged = current.toMutableList()
                for (message in messages) {
                    val index = byId[message.id]
                    if (index != null) {
                        merged[index] = message
                    } else {
                        byId[message.id] = merged.size
                        merged += message
                    }
                }
                merged
            }
        }
        if (roomId in failedRooms) return false
        return try {
            store.upsertMessages(roomId, messages).also { saved ->
                if (!saved) logSaveFailure(IOException("bounded record commit failed"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logSaveFailure(error)
            false
        }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
        val store = bounded
        if (store == null) {
            return saveSnapshotMutation(roomId) { current ->
                current.filterNot { it.id in ids }
            }
        }
        if (roomId in failedRooms) return false
        return try {
            if (!discarded.remember(roomId, ids)) return false
            store.deleteMessages(roomId, ids).also { saved ->
                if (!saved) logSaveFailure(IOException("bounded delete failed"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logSaveFailure(error)
            false
        }
    }

    @Synchronized
    override fun markAllRead(roomId: String): Boolean {
        val store = bounded
        if (store == null) {
            return saveSnapshotMutation(roomId) { current ->
                current.map { message ->
                    if (!message.isMine &&
                        !message.isSystem &&
                        message.status != dev.trainchat.model.MessageStatus.Read
                    ) {
                        if (message.hasIncompleteImage) message else message.copy(status = dev.trainchat.model.MessageStatus.Read)
                    } else {
                        message
                    }
                }
            }
        }
        if (roomId in failedRooms) return false
        return try {
            store.markAllRead(roomId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    override fun markRead(roomId: String, ids: Set<String>): Boolean {
        if (ids.isEmpty()) return true
        val store = bounded
        if (store == null) {
            return saveSnapshotMutation(roomId) { current ->
                current.map { message ->
                    val readable = message.id in ids &&
                        !message.isMine &&
                        !message.isSystem &&
                        !message.hasIncompleteImage
                    if (readable && message.status != dev.trainchat.model.MessageStatus.Read) {
                        message.copy(status = dev.trainchat.model.MessageStatus.Read)
                    } else {
                        message
                    }
                }
            }
        }
        if (roomId in failedRooms) return false
        return try {
            store.markRead(roomId, ids)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    @Synchronized
    override fun findRetryableIds(roomId: String, sinceMillis: Long, recipientKey: String?): List<String>? {
        val store = bounded ?: return findRetryableMine(roomId, sinceMillis, recipientKey).map { it.id }
        if (roomId in failedRooms) return null
        return try {
            store.findRetryableIds(roomId, sinceMillis, recipientKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun findRetryableIdsPage(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
        after: MessageScanCursor?,
        limit: Int,
    ): MessageScanPage<String>? {
        val store = bounded ?: return super<PagedMessageStore>.findRetryableIdsPage(roomId, sinceMillis, recipientKey, after, limit)
        if (roomId in failedRooms) return null
        return try {
            store.findRetryableIdsPage(roomId, sinceMillis, recipientKey, after, limit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticsLog.add("история: не удалось прочитать очередь отправки (${error.javaClass.simpleName})")
            null
        }
    }

    @Synchronized
    override fun findRetryableMine(roomId: String, sinceMillis: Long, recipientKey: String?): List<ChatMessage> {
        val store = bounded
        if (store == null) {
            val outcome = loadOutcome(roomId) as? HistoryLoad.Loaded ?: return emptyList()
            return outcome.messages.filter {
                it.isMine &&
                    it.status in setOf(
                        dev.trainchat.model.MessageStatus.Failed,
                        dev.trainchat.model.MessageStatus.Sending,
                        dev.trainchat.model.MessageStatus.Sent,
                        dev.trainchat.model.MessageStatus.Delivered,
                    ) &&
                    (it.sentAtMillis >= sinceMillis || (recipientKey != null && it.recipientKey == recipientKey))
            }
        }
        if (roomId in failedRooms) return emptyList()
        return try {
            store.findRetryableMine(roomId, sinceMillis, recipientKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun findReadReceiptTargets(roomId: String): List<Pair<String, String>> {
        val store = bounded
        if (store == null) {
            val outcome = loadOutcome(roomId) as? HistoryLoad.Loaded ?: return emptyList()
            return outcome.messages.filter {
                !it.isMine &&
                    !it.isSystem &&
                    it.status == dev.trainchat.model.MessageStatus.Read &&
                    !it.hasIncompleteImage
            }.mapNotNull { message ->
                message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it }
            }
        }
        if (roomId in failedRooms) return emptyList()
        return try {
            store.findReadReceiptTargets(roomId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticsLog.add("история: не удалось прочитать подтверждения (${error.javaClass.simpleName})")
            emptyList()
        }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun findReadReceiptTargetsPage(
        roomId: String,
        after: MessageScanCursor?,
        limit: Int,
    ): MessageScanPage<Pair<String, String>>? {
        val store = bounded ?: return super<PagedMessageStore>.findReadReceiptTargetsPage(roomId, after, limit)
        if (roomId in failedRooms) return null
        return try {
            store.findReadReceiptTargetsPage(roomId, after, limit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticsLog.add("история: не удалось прочитать подтверждения (${error.javaClass.simpleName})")
            null
        }
    }

    @Synchronized
    override fun unreadCount(roomId: String): Int? {
        val store = bounded ?: return null
        if (roomId in failedRooms) return null
        return try {
            store.unreadCount(roomId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    @Synchronized
    override fun unreadIncompleteIds(roomId: String): List<String> = try {
        bounded?.unreadIncompleteIds(roomId).orEmpty()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList()
    }

    @Synchronized
    override fun unreadIncompleteCount(roomId: String): Int? {
        val store = bounded ?: return null
        if (roomId in failedRooms) return null
        return try {
            store.unreadIncompleteCount(roomId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun saveSnapshotMutation(roomId: String, transform: (List<ChatMessage>) -> List<ChatMessage>): Boolean {
        val outcome = loadOutcome(roomId)
        if (outcome is HistoryLoad.Unsupported || outcome is HistoryLoad.Error) return false
        val existing = (outcome as? HistoryLoad.Loaded)?.messages.orEmpty()
        return save(roomId, transform(existing))
    }

    @Suppress("TooGenericExceptionCaught")
    private fun guardedHistory(roomId: String, read: () -> HistoryLoad): HistoryLoad = try {
        val outcome = read()
        failedRooms.remove(roomId)
        lostKeyRooms.remove(roomId)
        outcome
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        if (error.isLostKey()) lostKeyRooms.add(roomId)
        failedRooms.add(roomId)
        DiagnosticsLog.add("ошибка чтения истории (${error.javaClass.simpleName})")
        generateSequence(error as Throwable?) { it.cause }
            .filterIsInstance<UnsupportedRoomHistoryException>()
            .firstOrNull()
            ?.let { HistoryLoad.Unsupported(it.version) }
            ?: HistoryLoad.Error
    } catch (_: OutOfMemoryError) {
        failedRooms.add(roomId)
        HistoryLoad.Error
    }

    @Synchronized
    override fun loadPending(roomId: String): List<ChatMessage>? = loadPendingChanges(roomId)?.messages

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun loadPendingChanges(roomId: String): PendingChanges? {
        val target = pendingFile(roomId)
        if (!hasRecoverablePendingCopy(target)) {
            return PendingChanges()
        }
        return try {
            val pending = writerFor(target).readRecoverable(target) { candidate -> readPendingSnapshot(target, candidate.readBytes()) }
            if (pending == null || pending.roomId != roomId) {
                PendingChanges()
            } else {
                PendingChanges(
                    messages = pending.messages,
                    deletedIds = pending.deletedIds.toSet(),
                    markAllRead = pending.markAllRead,
                    readIds = pending.readIds?.toSet(),
                )
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticsLog.add("история: не удалось прочитать ожидающие записи (${error.javaClass.simpleName})")
            null
        }
    }

    private fun readPendingSnapshot(target: File, bytes: ByteArray): StoredPendingHistory {
        if (bytes.size < EncryptedFileFormat.LEGACY_MIN_BYTES) throw CiphertextCorruptedException("truncated pending history")
        val plain = cipher.decryptArtifact(target.name, bytes).toString(Charsets.UTF_8)
        return try {
            historyJson.decodeFromString<StoredPendingHistory>(plain)
        } catch (_: SerializationException) {
            throw CiphertextCorruptedException("invalid pending history")
        }
    }

    private fun hasRecoverablePendingCopy(target: File): Boolean = listOf(
        target,
        File(target.parentFile, target.name + ".tmp"),
        File(target.parentFile, target.name + ".tmp.write"),
        File(target.parentFile, target.name + ".bak"),
    ).any(File::exists)

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun savePending(roomId: String, messages: List<ChatMessage>): Boolean = savePendingChanges(
        roomId,
        PendingChanges(messages = messages),
    )

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean = try {
        val target = pendingFile(roomId)
        target.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                throw IOException("не удалось создать каталог истории")
            }
        }
        val payload = StoredPendingHistory(
            roomId = roomId,
            messages = changes.messages,
            deletedIds = changes.deletedIds.toList(),
            markAllRead = changes.markAllRead,
            readIds = changes.readIds?.toList(),
        )
        val bytes = cipher.encryptArtifact(target.name, historyJson.encodeToString(payload).toByteArray(Charsets.UTF_8))
        writerFor(target).writeAtomic(target, bytes).also { saved ->
            if (!saved) logSaveFailure(IOException("не удалось заменить ${target.name}"))
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        logSaveFailure(error)
        false
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun clearPending(roomId: String): Boolean = try {
        writerFor(pendingFile(roomId)).clear(pendingFile(roomId))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun pendingFile(roomId: String): File {
        val directory = roomDirectory ?: file.parentFile ?: File(".")
        return File(directory, "history-${historyRoomDigest(roomId)}.pending.enc")
    }

    private fun writerFor(t: File): AtomicFileWriter = if (t == file) {
        writer
    } else {
        AtomicFileWriter(rename = AtomicFileWriter.Companion::atomicReplace)
    }

    @Suppress("TooGenericExceptionCaught") // Ошибка Keystore/шифрования и атомарной записи должна стать результатом save=false.
    private fun saveTo(roomId: String, messages: List<ChatMessage>, target: File): Boolean {
        if (roomId in failedRooms) return false
        return try {
            val bytes = cipher.encrypt(encodeHistory(roomId, messages))
            target.parentFile?.let { parent ->
                if (!parent.exists() && !parent.mkdirs()) {
                    throw IOException("не удалось создать каталог истории")
                }
            }
            writerFor(target).writeAtomic(target, bytes).also { saved ->
                if (!saved) logSaveFailure(IOException("не удалось заменить ${target.name}"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logSaveFailure(error)
            false
        }
    }

    @Synchronized
    @Suppress("TooGenericExceptionCaught")
    override fun clear(): Boolean = try {
        clearHistory()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun clearHistory(): Boolean {
        val children = roomDirectory?.let(listFiles)
        if (roomDirectory?.exists() == true && children == null) return false
        val roomFiles = children.orEmpty()
            .mapNotNull { child -> ROOM_HISTORY_ARTIFACT.matchEntire(child.name)?.groupValues?.get(1) }
            .distinct()
            .map { baseName -> File(roomDirectory, baseName) }
        if (!(roomFiles + file).all(::rememberDiscardedSnapshot)) return false
        val cleared = bounded?.clearAll(discarded::remember) ?: roomFiles.all { AtomicFileWriter().clear(it) }
        if (!cleared || !writer.clear(file)) return false
        if (lostKeyRooms.isNotEmpty()) {
            if (!discarded.clearBeforeKeyReset(listFiles)) return false
            if (!clearPendingDeleteArtifactsForKeyReset()) return false
            cipher.resetKey()
        }
        lostKeyRooms.clear()
        failedRooms.clear()
        return true
    }

    private fun clearPendingDeleteArtifactsForKeyReset(): Boolean {
        val directory = roomDirectory ?: file.absoluteFile.parentFile ?: return true
        if (!directory.exists()) return true
        val children = listFiles(directory) ?: return false
        val names = children.mapNotNull { child ->
            PENDING_DELETE_ARTIFACT.matchEntire(child.name)?.groupValues?.get(1)
        }.distinct()
        return names.all { name -> pendingDeleteWriter.clear(File(directory, name)) }
    }

    private fun rememberDiscardedSnapshot(target: File): Boolean {
        val snapshot = readDiscardedSnapshot(target) ?: return true
        return discarded.remember(snapshot.roomId, snapshot.ids)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readDiscardedSnapshot(target: File): DiscardedMessages? = try {
        writerFor(target).readRecoverable(target) { candidate ->
            if (target.name.endsWith(".pending.enc")) {
                val pending = readPendingSnapshot(target, candidate.readBytes())
                pending.roomId?.let { DiscardedMessages(it, pending.messages.mapTo(mutableSetOf()) { it.id } + pending.deletedIds) }
            } else {
                val ids = mutableSetOf<String>()
                val document = candidate.inputStream().use { input ->
                    cipher.decryptingStream(input).use { plain ->
                        LegacyHistoryReader(historyJson, plain).readDocument { ids.add(it.id) }
                    }
                }
                document.roomId?.let { DiscardedMessages(it, ids) }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Explicit clear must still remove an unreadable or unsupported history.
        null
    }

    private fun roomFile(roomId: String): File {
        val directory = roomDirectory ?: return file
        return File(directory, "history-${historyRoomDigest(roomId)}.enc")
    }

    private fun hasRecoverableCopy(target: File): Boolean = target.exists() ||
        File(target.parentFile, target.name + ".tmp").exists() ||
        File(target.parentFile, target.name + ".tmp.write").exists() ||
        File(target.parentFile, target.name + ".bak").exists()

    private val logLock = Any()
    private var lastSaveErrorLogAt: Long? = null
    private var suppressedSaveErrors = 0

    /**
     * Троттлинг: сбой записи может повторяться каждые 3 секунды, и без
     * ограничения диагностика разрастается до тысяч одинаковых строк.
     */
    private fun logSaveFailure(e: Exception) {
        val now = logClockMillis()
        synchronized(logLock) {
            val previous = lastSaveErrorLogAt
            if (previous != null && now - previous < SAVE_ERROR_LOG_INTERVAL_MS) {
                suppressedSaveErrors++
                return
            }
            val suppressed = if (suppressedSaveErrors > 0) {
                " (подавлено повторов: $suppressedSaveErrors)"
            } else {
                ""
            }
            DiagnosticsLog.addFailure("история: не удалось сохранить комнату$suppressed", e)
            lastSaveErrorLogAt = now
            suppressedSaveErrors = 0
        }
    }

    private companion object {
        val ROOM_HISTORY_ARTIFACT = Regex("""(history-[0-9a-f]{64}(?:\.pending)?\.enc)(?:\.tmp(?:\.write)?|\.bak)?""")
        val PENDING_DELETE_ARTIFACT = Regex("""(delete-intent-[0-9a-f]{64}-[0-9a-f]{64}\.enc)(?:\.tmp(?:\.write)?|\.bak)?""")
        const val SAVE_ERROR_LOG_INTERVAL_MS = 60_000L
    }
}
