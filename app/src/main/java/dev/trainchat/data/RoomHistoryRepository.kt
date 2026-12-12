package dev.trainchat.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.diag.DiagnosticsLog
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class RoomHistoryEntry(
    val id: String,
    val peerName: String?,
    val displayName: String,
    val hostAddress: String?,
    val port: Int,
    val pskBase64: String,
    val wifiSsid: String?,
    val wifiPassword: String?,
    val lastConnectedAt: Long,
    val wasHost: Boolean,
) {
    fun toPayload(): PairingPayload = PairingPayload(
        port = port,
        pskBase64 = pskBase64,
        displayName = displayName,
        wifiSsid = wifiSsid,
        wifiPassword = wifiPassword,
        hostAddress = hostAddress,
    )
}

/** Последняя комната: кнопка «Вернуться» после перезапуска. */
@Serializable
data class LastSession(
    val role: String,
    val payload: String,
    val savedAt: Long,
)

/** Новый формат файла: история комнат и последняя сессия в одном шифре. */
@Serializable
data class RoomHistoryFile(
    val entries: List<RoomHistoryEntry> = emptyList(),
    val lastSession: LastSession? = null,
)

/**
 * История комнат и последняя сессия в одном зашифрованном файле.
 * PSK и Wi-Fi-пароль не лежат открытым текстом; ключ — в Android Keystore.
 *
 * Оба поля живут в одном файле, поэтому любой writer пишет их вместе:
 * иначе `remember()` затирал бы `lastSession` (и наоборот).
 */
object RoomHistoryRepository {

    private const val PREFS_NAME = "trainchat"
    private const val FILE_NAME = "room_history.enc"
    private const val LEGACY_KEY_ROLE = "session_role"
    private const val LEGACY_KEY_PAYLOAD = "session_payload"
    private const val LEGACY_KEY_AT = "session_at"

    private val json = Json { ignoreUnknownKeys = true }

    /** Синхронный API (вызывается с Main), поэтому обычный монитор, а не Mutex. */
    private val lock = Any()

    /**
     * App-scoped IO-актор. Все записи (init/remember/saveSession/clear) идут
     * строго по очереди в IO: Keystore, AES и файл больше не трогают Main.
     * Синхронные методы оставлены для тестов и для чтения сразу после
     * записи; продовый код вызывает *Async-варианты.
     */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeQueue = Channel<() -> Unit>(Channel.UNLIMITED)

    init {
        ioScope.launch {
            for (task in writeQueue) {
                runCatching { task() }
            }
        }
    }

    private var cipher: RoomHistoryCipher = AndroidKeyStoreCipher

    /**
     * Атомарная запись файла истории. Выделен в [AtomicFileWriter] и
     * подменяется через [resetForTests]: тесты должны моделировать сбой
     * rename/записи, не завися от поведения реальной ФС.
     */
    private var writer: AtomicFileWriter = AtomicFileWriter()

    @Volatile
    private var initialized = false

    /** Файл не прочитан (I/O/KeyStore): до успешного чтения писать нельзя. */
    @Volatile
    private var readFailed = false

    private lateinit var file: File

    private val _entries = MutableStateFlow<List<RoomHistoryEntry>>(emptyList())
    val entries: StateFlow<List<RoomHistoryEntry>> = _entries.asStateFlow()

    private val _lastSession = MutableStateFlow<LastSession?>(null)
    val lastSession: StateFlow<LastSession?> = _lastSession.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        val appContext = context.applicationContext
        synchronized(lock) {
            if (initialized) return
            // Флаг ставится в самом конце: до этого init не считается
            // завершённым, иначе параллельный вызов увидит lateinit `file`.
            file = File(appContext.filesDir, FILE_NAME)
            val loaded = load()
            _entries.value = loaded.entries
            _lastSession.value = loaded.lastSession
            readFailed = loaded.readFailed
            if (loaded.readFailed) {
                // Файл не прочитан: не перезаписываем его и не мигрируем
                // legacy-prefs, иначе транзиентный сбой станет потерей.
                initialized = true
                return
            }
            if (loaded.rewrite) {
                writeLocked(loaded.entries, loaded.lastSession)
            }
            migrateLegacyPrefs(appContext)
            initialized = true
        }
    }

    /** Инициализация вне Main: вызывается из AppGraph на старте приложения. */
    fun initAsync(context: Context) {
        writeQueue.trySend { init(context) }
    }

    /** Постановка записи в IO-актор без блокировки вызывающего потока. */
    private fun enqueue(task: () -> Unit) {
        if (!writeQueue.trySend(task).isSuccess) {
            // Очередь не ограничена, сюда попадаем только после закрытия;
            // тогда лучше выполнить синхронно, чем потерять изменение.
            task()
        }
    }

    fun rememberAsync(payload: PairingPayload, peerName: String?, wasHost: Boolean) {
        enqueue { remember(payload, peerName, wasHost) }
    }

    fun saveSessionAsync(role: String, payload: PairingPayload) {
        enqueue { saveSession(role, payload) }
    }

    fun clearLastSessionAsync() {
        enqueue { clearLastSession() }
    }

    fun clearAsync() {
        enqueue { clear() }
    }

    fun remember(payload: PairingPayload, peerName: String?, wasHost: Boolean) {
        if (payload.pskBase64.isBlank()) return
        synchronized(lock) {
            if (!initialized) return
            val entry = RoomHistoryEntry(
                id = UUID.randomUUID().toString(),
                peerName = peerName,
                displayName = payload.displayName,
                hostAddress = payload.hostAddress,
                port = payload.port,
                pskBase64 = payload.pskBase64,
                wifiSsid = payload.wifiSsid,
                wifiPassword = payload.wifiPassword,
                lastConnectedAt = System.currentTimeMillis(),
                wasHost = wasHost,
            )
            // PSK входит в идентичность комнаты: у двух комнат на одном
            // адресе и порту ключи разные, и затирать их нельзя.
            val existing = _entries.value.firstOrNull {
                it.port == entry.port &&
                    it.hostAddress == entry.hostAddress &&
                    it.peerName == entry.peerName &&
                    it.wasHost == entry.wasHost &&
                    it.pskBase64 == entry.pskBase64
            }
            val updated = (_entries.value.filterNot { it.id == existing?.id } + entry)
                .sortedByDescending { it.lastConnectedAt }
                .take(20)
            _entries.value = updated
            writeLocked(updated, _lastSession.value)
        }
    }

    /**
     * Запомнить последнюю комнату. Hotspot-комната не сохраняется: SSID
     * и пароль живут только в этом процессе, после перезапуска «Вернуться»
     * отправил бы гостя в несуществующую сеть.
     */
    fun saveSession(role: String, payload: PairingPayload) {
        synchronized(lock) {
            if (!initialized) return
            _lastSession.value = if (payload.hasWifi) {
                null
            } else {
                LastSession(
                    role = role,
                    payload = payload.encode(),
                    savedAt = System.currentTimeMillis(),
                )
            }
            writeLocked(_entries.value, _lastSession.value)
        }
    }

    /**
     * Закрыть комнату, не стирая историю: «Вернуться» больше не предлагается.
     * A7: пишем null даже если в памяти уже null — иначе неудачная запись
     * hotspot-сессии оставляет прежнюю сессию на диске.
     */
    fun clearLastSession() {
        synchronized(lock) {
            if (!initialized) return
            _lastSession.value = null
            writeLocked(_entries.value, null)
        }
    }

    /** Очистить список комнат. Последнюю сессию не трогаем: это не история. */
    fun clear() {
        synchronized(lock) {
            if (!initialized) return
            _entries.value = emptyList()
            writeLocked(emptyList(), _lastSession.value)
            // Карантин и временный файл тоже могут содержать старые PSK
            // и Wi-Fi-пароли: после «Очистить историю» их не должно быть.
            File(file.parentFile, "$FILE_NAME.bak").delete()
            File(file.parentFile, "$FILE_NAME.tmp").delete()
        }
    }

    private data class LoadResult(
        val entries: List<RoomHistoryEntry>,
        val lastSession: LastSession?,
        val rewrite: Boolean = false,
        /** Файл не прочитан (I/O/KeyStore): писать поверх нельзя. */
        val readFailed: Boolean = false,
    )

    private fun load(): LoadResult {
        if (!file.exists()) return LoadResult(emptyList(), null)
        val bytes = runCatching { file.readBytes() }.getOrElse {
            DiagnosticsLog.add("история комнат: файл не прочитан: ${it.message}")
            return LoadResult(emptyList(), null, readFailed = true)
        }
        if (bytes.size <= EncryptedFileFormat.IV_BYTES) {
            // Слишком короткий файл — точно битый: карантин, ключ не трогаем.
            quarantine()
            return LoadResult(emptyList(), null)
        }
        val plain = try {
            cipher.decrypt(bytes)
        } catch (error: Throwable) {
            return LoadResult(emptyList(), null, readFailed = handleCryptoFailure(error))
        }
        val text = plain.toString(Charsets.UTF_8)
        val legacyFormat = cipher.needsRewrite(bytes)

        // Новый формат. SerializationException здесь — не повод удалять ключ.
        try {
            val parsed = json.decodeFromString<RoomHistoryFile>(text)
            // Успешная загрузка: карантинный .bak больше не нужен.
            deleteQuarantine()
            return LoadResult(parsed.entries, parsed.lastSession, rewrite = legacyFormat)
        } catch (_: SerializationException) {
            // ниже пробуем старый формат: List<RoomHistoryEntry>
        }

        return try {
            val legacy = json.decodeFromString<List<RoomHistoryEntry>>(text)
            deleteQuarantine()
            // Перезаписываем в новый формат, иначе следующее сохранение
            // истории потеряет её из-за несовместимой структуры.
            LoadResult(entries = legacy, lastSession = null, rewrite = true)
        } catch (_: SerializationException) {
            quarantine()
            LoadResult(emptyList(), null)
        }
    }

    /**
     * @return true — файл оставлен на месте (транзиентный сбой), писать
     *   поверх него нельзя.
     */
    private fun handleCryptoFailure(error: Throwable): Boolean {
        if (error.isCorruptCiphertext()) {
            // Несовпадение тега — это может быть битый файл, а не потерянный
            // ключ. Карантин сохраняем, ключ НЕ удаляем: иначе повреждённый
            // файл (или подменённый, или со снятым AAD-префиксом) уничтожал
            // бы историю навсегда. Ключ сбрасываем только когда Keystore
            // сам сообщает, что он непригоден.
            quarantine()
            DiagnosticsLog.add("история комнат: файл повреждён, копия сохранена в .bak")
            return false
        }
        if (!error.isLostKey()) {
            // I/O и прочее: файл не удаляем — возможно, прочитается позже.
            DiagnosticsLog.add("история комнат: ошибка чтения: ${error.message}")
            return true
        }
        // Сначала убираем битый файл, только потом ключ: иначе карантин
        // нечего будет делать, а данные потеряются без следа.
        quarantine()
        cipher.resetKey()
        DiagnosticsLog.add("история комнат: ключ повреждён, история сброшена")
        return false
    }

    private fun deleteQuarantine() {
        runCatching { File(file.parentFile, "$FILE_NAME.bak").delete() }
    }

    private fun quarantine() {
        runCatching {
            val backup = File(file.parentFile, "$FILE_NAME.bak")
            if (backup.exists()) backup.delete()
            if (file.exists() && !file.renameTo(backup)) file.delete()
        }
    }

    /**
     * Единственный writer: оба поля кодируются из состояния, прочитанного
     * под тем же локом, поэтому lost update невозможен.
     *
     * Запись идёт через [AtomicFileWriter.writeAtomic]: прямой записи в
     * основной файл здесь нет, поэтому сбой не оставит битую историю
     * поверх старой. При неудачном rename старый файл остаётся нетронутым,
     * а новые данные — в `*.tmp` (они могут быть их единственной копией).
     * @return true — файл записан.
     */
    private fun writeLocked(
        entries: List<RoomHistoryEntry>,
        lastSession: LastSession?,
    ): Boolean = try {
        if (readFailed) {
            // Файл не прочитан: запись поверх могла бы уничтожить список
            // комнат и PSK. Пробуем снова только при следующем запуске.
            DiagnosticsLog.add("история комнат: запись отложена — файл не прочитан")
            return false
        }
        val plain = json.encodeToString(RoomHistoryFile(entries, lastSession))
            .toByteArray(Charsets.UTF_8)
        val encrypted = cipher.encrypt(plain)
        val written = writer.writeAtomic(file, encrypted)
        if (!written) {
            // Файл не заменён, но данные не потеряны: лежат в tmp.
            DiagnosticsLog.add(
                "история комнат: не удалось заменить файл, " +
                    "новые данные сохранены в ${file.name}.tmp",
            )
        }
        written
    } catch (error: Throwable) {
        DiagnosticsLog.add("история комнат: не удалось сохранить: ${error.message}")
        false
    }

    /**
     * Перенос из 2.3.1: старые ключи читаются напрямую из prefs, а удаляются
     * только после успешной зашифрованной записи — при сбое сессия не теряется.
     */
    private fun migrateLegacyPrefs(context: Context) {
        val prefs: SharedPreferences =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val payload = prefs.getString(LEGACY_KEY_PAYLOAD, null)
        val role = prefs.getString(LEGACY_KEY_ROLE, null)
        val savedAt = prefs.getLong(LEGACY_KEY_AT, 0L)

        // A7: при любом неполном наборе удаляем ВСЕ три ключа. Раньше
        // early return оставлял «хвосты» session_* в открытых prefs навсегда.
        if (payload == null || role == null || savedAt <= 0L) {
            dropLegacyPrefs(prefs)
            return
        }

        // Не тащим в «Вернуться» hotspot-сессию (её сеть после перезапуска
        // недоступна) и мусор, который не декодируется.
        val decoded = runCatching { PairingPayload.decode(payload) }.getOrNull()
        if (decoded == null || decoded.hasWifi) {
            dropLegacyPrefs(prefs)
            return
        }

        val legacy = LastSession(role = role, payload = payload, savedAt = savedAt)
        val existing = _lastSession.value
        val chosen = if (existing != null && existing.savedAt >= legacy.savedAt) existing else legacy
        _lastSession.value = chosen
        if (writeLocked(_entries.value, chosen)) dropLegacyPrefs(prefs)
        // При сбое записи ключи оставляем: так сессия не потеряется,
        // а миграция повторится при следующем запуске.
    }

    private fun dropLegacyPrefs(prefs: SharedPreferences) {
        if (!prefs.contains(LEGACY_KEY_ROLE) &&
            !prefs.contains(LEGACY_KEY_PAYLOAD) &&
            !prefs.contains(LEGACY_KEY_AT)
        ) {
            return
        }
        prefs.edit {
            remove(LEGACY_KEY_ROLE)
            remove(LEGACY_KEY_PAYLOAD)
            remove(LEGACY_KEY_AT)
        }
    }

    /** Только для unit-тестов: эмулировать потерянное состояние в памяти. */
    internal fun clearLastSessionInMemoryForTests() {
        synchronized(lock) { _lastSession.value = null }
    }

    /**
     * Только для unit-тестов: подменить шифр и атомарную запись,
     * сбросив кэш синглтона. Без аргумента writer возвращается дефолтный.
     */
    internal fun resetForTests(
        testCipher: RoomHistoryCipher,
        testWriter: AtomicFileWriter = AtomicFileWriter(),
    ) {
        // Сначала доигрываем очередь: иначе запись, поставленная предыдущим
        // тестом, могла бы выполниться уже поверх нового состояния и файла.
        kotlinx.coroutines.runBlocking {
            val done = kotlinx.coroutines.CompletableDeferred<Unit>()
            writeQueue.send {
                synchronized(lock) {
                    cipher = testCipher
                    writer = testWriter
                    initialized = false
                    readFailed = false
                    _entries.value = emptyList()
                    _lastSession.value = null
                }
                done.complete(Unit)
            }
            kotlinx.coroutines.withTimeout(5_000) { done.await() }
        }
    }

    /**
     * Только для unit-тестов: результат записи напрямую, когда продовый
     * API возвращает Unit и не даёт проверить, заменился ли файл.
     */
    internal fun writeForTests(
        entries: List<RoomHistoryEntry>,
        lastSession: LastSession?,
    ): Boolean = synchronized(lock) { writeLocked(entries, lastSession) }
}
