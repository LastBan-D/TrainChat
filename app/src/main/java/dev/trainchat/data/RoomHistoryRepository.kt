package dev.trainchat.data

import android.content.Context
import android.content.SharedPreferences
import dev.trainchat.connect.SessionHistory
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.diag.DiagnosticsLog
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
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
    /** Ключ подписи хоста из QR v5: без него переподключение из истории теряло pinning. */
    val hostSigningKey: String? = null,
) {
    fun toPayload(): PairingPayload = PairingPayload(
        port = port,
        pskBase64 = pskBase64,
        displayName = displayName,
        wifiSsid = wifiSsid,
        wifiPassword = wifiPassword,
        hostAddress = hostAddress,
        hostSigningKey = hostSigningKey,
    )
}

/** Последняя комната: кнопка «Вернуться» после перезапуска. */
@Serializable
data class LastSession(
    val role: String,
    val payload: String,
    val savedAt: Long,
    /** Последний известный этап: connecting / hosting / connected. */
    val stage: String = "connected",
)

/** Новый формат файла: история комнат и последняя сессия в одном шифре. */
@Serializable
data class RoomHistoryFile(
    val entries: List<RoomHistoryEntry> = emptyList(),
    val lastSession: LastSession? = null,
    val schemaVersion: Int = CURRENT_ROOM_HISTORY_SCHEMA,
)

internal const val CURRENT_ROOM_HISTORY_SCHEMA = 1
private class UnsupportedRoomHistorySchemaException(val version: Int) : Exception("unknown room history schema: $version")

/** Reads the current envelope and the earlier bare entry-list snapshot. */
internal fun decodeRoomHistorySnapshot(text: String): RoomHistoryFile {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    return try {
        json.decodeFromString<RoomHistoryFile>(text)
    } catch (_: SerializationException) {
        try {
            RoomHistoryFile(entries = json.decodeFromString<List<RoomHistoryEntry>>(text))
        } catch (_: SerializationException) {
            throw CiphertextCorruptedException("неверный формат истории комнат")
        }
    }
}

/**
 * История комнат и последняя сессия в одном зашифрованном файле.
 * PSK и Wi-Fi-пароль не лежат открытым текстом; ключ — в Android Keystore.
 *
 * Оба поля живут в одном файле, поэтому любой writer пишет их вместе:
 * иначе `remember()` затирал бы `lastSession` (и наоборот).
 */
enum class RoomHistoryIssue { Read, Save, Clear }

@Suppress("TooManyFunctions") // One serialized repository owns the room snapshot and its migration queue.
object RoomHistoryRepository : SessionHistory {

    private const val PREFS_NAME = "trainchat"
    private const val FILE_NAME = "room_history.enc"
    private const val LEGACY_KEY_ROLE = "session_role"
    private const val LEGACY_KEY_PAYLOAD = "session_payload"
    private const val LEGACY_KEY_AT = "session_at"

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** Сериализует загрузку, восстановление, запись и очистку снимка. */
    private val lock = Any()

    /**
     * App-scoped IO-актор. Все записи (init/remember/saveSession/clear) идут
     * строго по очереди в IO: Keystore, AES и файл больше не трогают Main.
     * Публичные методы ставят операции в очередь.
     */
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeQueue = Channel<() -> Unit>(Channel.UNLIMITED)

    init {
        ioScope.launch { drainWrites() }
    }

    @Suppress("TooGenericExceptionCaught") // Следующая задача должна выполняться после ошибки провайдера.
    private suspend fun drainWrites() {
        for (task in writeQueue) {
            try {
                task()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                DiagnosticsLog.add("история комнат: ошибка операции (${error.javaClass.simpleName})")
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

    private var lostKey = false
    private var clearPending = false

    private lateinit var file: File
    private lateinit var legacyPrefs: SharedPreferences

    private val _issue = MutableStateFlow<RoomHistoryIssue?>(null)
    val issue: StateFlow<RoomHistoryIssue?> = _issue.asStateFlow()

    private val _entries = MutableStateFlow<List<RoomHistoryEntry>>(emptyList())
    val entries: StateFlow<List<RoomHistoryEntry>> = _entries.asStateFlow()

    private val _lastSession = MutableStateFlow<LastSession?>(null)
    val lastSession: StateFlow<LastSession?> = _lastSession.asStateFlow()

    private val _loaded = MutableStateFlow(false)

    /** Асинхронная загрузка завершена (успешно или с ошибкой чтения). */
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        val appContext = context.applicationContext
        synchronized(lock) {
            if (initialized) return
            // Флаг ставится в самом конце: до этого init не считается
            // завершённым, иначе параллельный вызов увидит lateinit `file`.
            file = File(appContext.filesDir, FILE_NAME)
            legacyPrefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val loaded = load()
            _entries.value = loaded.entries
            _lastSession.value = loaded.lastSession
            readFailed = loaded.readFailed
            if (loaded.readFailed) {
                _issue.value = RoomHistoryIssue.Read
                // Файл не прочитан: не перезаписываем его и не мигрируем
                // legacy-prefs, иначе транзиентный сбой станет потерей.
                initialized = true
                _loaded.value = true
                return
            }
            if (loaded.rewrite) {
                writeLocked(loaded.entries, loaded.lastSession)
            }
            migrateLegacyPrefs(legacyPrefs)
            initialized = true
            _loaded.value = true
        }
    }

    /** Инициализация вне Main: вызывается из AppGraph на старте приложения. */
    fun initAsync(context: Context) {
        writeQueue.trySend { init(context) }
    }

    /** Постановка записи в IO-актор без блокировки вызывающего потока. */
    private fun enqueue(task: () -> Unit) {
        if (writeQueue.trySend(task).isFailure) {
            DiagnosticsLog.add("история комнат: очередь записи недоступна")
        }
    }

    fun retryAsync() {
        enqueue {
            synchronized(lock) {
                if (!initialized) return@synchronized
                if (readFailed && !clearPending) {
                    val loaded = load()
                    if (loaded.readFailed) return@synchronized
                    _entries.value = loaded.entries
                    _lastSession.value = loaded.lastSession
                    readFailed = false
                    _issue.value = null
                    if (!loaded.rewrite) return@synchronized
                }
                writeLocked(_entries.value, _lastSession.value)
            }
        }
    }

    fun rememberAsync(payload: PairingPayload, peerName: String?, wasHost: Boolean) {
        enqueue { remember(payload, peerName, wasHost) }
    }

    override fun saveSessionAsync(role: String, payload: PairingPayload, stage: String) {
        enqueue { saveSession(role, payload, stage) }
    }

    override fun clearLastSessionAsync() {
        enqueue { clearLastSession() }
    }

    fun clearAsync() {
        enqueue { clear() }
    }

    private fun remember(payload: PairingPayload, peerName: String?, wasHost: Boolean) {
        if (payload.pskBase64.isBlank()) return
        synchronized(lock) {
            if (!initialized || readFailed) return
            // PSK входит в идентичность комнаты: у двух комнат на одном
            // адресе и порту ключи разные, и затирать их нельзя.
            val existing = _entries.value.firstOrNull {
                it.port == payload.port &&
                    it.hostAddress == payload.hostAddress &&
                    it.peerName == peerName &&
                    it.wasHost == wasHost &&
                    it.pskBase64 == payload.pskBase64
            }
            val entry = RoomHistoryEntry(
                id = existing?.id ?: UUID.randomUUID().toString(),
                peerName = peerName,
                displayName = payload.displayName,
                hostAddress = payload.hostAddress,
                port = payload.port,
                pskBase64 = payload.pskBase64,
                wifiSsid = payload.wifiSsid,
                wifiPassword = payload.wifiPassword,
                lastConnectedAt = System.currentTimeMillis(),
                wasHost = wasHost,
                // Старые записи 2.4.0 не содержат ключа: не затираем его,
                // если он уже известен, и сохраняем новый из QR/сессии.
                hostSigningKey = payload.hostSigningKey ?: existing?.hostSigningKey,
            )
            val updated = (_entries.value.filterNot { it.id == existing?.id } + entry)
                .sortedByDescending { it.lastConnectedAt }
            _entries.value = updated
            writeLocked(updated, _lastSession.value)
        }
    }

    /**
     * Запомнить последнюю комнату. Hotspot-комната не сохраняется: SSID
     * и пароль живут только в этом процессе, после перезапуска «Вернуться»
     * отправил бы гостя в несуществующую сеть.
     */
    private fun saveSession(role: String, payload: PairingPayload, stage: String) {
        synchronized(lock) {
            if (!initialized || readFailed) return
            _lastSession.value = if (payload.hasWifi) {
                null
            } else {
                LastSession(
                    role = role,
                    payload = payload.encode(),
                    savedAt = System.currentTimeMillis(),
                    stage = stage,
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
    private fun clearLastSession() {
        synchronized(lock) {
            if (!initialized || readFailed) return
            _lastSession.value = null
            writeLocked(_entries.value, null)
        }
    }

    /** Очистить недавние комнаты и сохранённый маршрут восстановления. */
    private fun clear() {
        synchronized(lock) {
            if (!initialized) return
            clearPending = true
            _entries.value = emptyList()
            _lastSession.value = null
            writeLocked(emptyList(), null)
        }
    }

    private data class LoadResult(
        val entries: List<RoomHistoryEntry>,
        val lastSession: LastSession?,
        val rewrite: Boolean = false,
        val readFailed: Boolean = false,
    )

    @Suppress("TooGenericExceptionCaught") // Ошибка Keystore останавливает автоматическую запись.
    private fun load(): LoadResult = try {
        writer.readRecoverable(file, ::readSnapshot) ?: LoadResult(emptyList(), null)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        lostKey = lostKey || error.isLostKey()
        DiagnosticsLog.add("история комнат: файл не прочитан (${error.javaClass.simpleName})")
        LoadResult(emptyList(), null, readFailed = true)
    }

    @Suppress("ThrowsCount")
    private fun readSnapshot(source: File): LoadResult {
        val bytes = source.readBytes()
        if (bytes.size < EncryptedFileFormat.LEGACY_MIN_BYTES) {
            throw CiphertextCorruptedException("обрезанный файл истории комнат")
        }
        val text = cipher.decrypt(bytes).toString(Charsets.UTF_8)
        val snapshot = decodeRoomHistorySnapshot(text)
        if (snapshot.schemaVersion != CURRENT_ROOM_HISTORY_SCHEMA) {
            throw UnsupportedRoomHistorySchemaException(snapshot.schemaVersion)
        }
        val hasSchemaMarker = text.contains("\"schemaVersion\"")
        return LoadResult(
            snapshot.entries,
            snapshot.lastSession,
            rewrite = cipher.needsRewrite(bytes) || !hasSchemaMarker,
        )
    }

    private fun writeLocked(entries: List<RoomHistoryEntry>, lastSession: LastSession?): Boolean {
        if (readFailed && !clearPending) return false
        val written = try {
            // Clear legacy preferences first so a restart cannot import them
            // after the empty snapshot has already been committed.
            if (clearPending && !dropLegacyPrefs(legacyPrefs)) {
                false
            } else {
                if (clearPending && lostKey) {
                    cipher.resetKey()
                    lostKey = false
                }
                val plain = json.encodeToString(RoomHistoryFile(entries, lastSession)).toByteArray(Charsets.UTF_8)
                writer.writeAtomic(file, cipher.encrypt(plain)) &&
                    (!clearPending || writer.clearCopies(file))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (written) {
            clearPending = false
            readFailed = false
            _issue.value = null
        } else {
            _issue.value = if (clearPending) RoomHistoryIssue.Clear else RoomHistoryIssue.Save
            DiagnosticsLog.add("история комнат: операция записи не завершена")
        }
        return written
    }

    /**
     * Перенос из 2.3.1: старые ключи читаются напрямую из prefs, а удаляются
     * только после успешной зашифрованной записи — при сбое сессия не теряется.
     */
    private fun migrateLegacyPrefs(prefs: SharedPreferences) {
        val payload = prefs.getString(LEGACY_KEY_PAYLOAD, null)
        val role = prefs.getString(LEGACY_KEY_ROLE, null)
        val savedAt = prefs.getLong(LEGACY_KEY_AT, 0L)

        // A7: при любом неполном наборе удаляем ВСЕ три ключа. Раньше
        // early return оставлял «хвосты» session_* в открытых prefs навсегда.
        if (payload == null || role == null || savedAt <= 0L) {
            if (payload != null || role != null || prefs.contains(LEGACY_KEY_AT)) dropLegacyPrefs(prefs)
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

    private fun dropLegacyPrefs(prefs: SharedPreferences): Boolean = prefs.edit()
        .remove(LEGACY_KEY_ROLE)
        .remove(LEGACY_KEY_PAYLOAD)
        .remove(LEGACY_KEY_AT)
        .commit()
        .also { removed ->
            if (!removed) DiagnosticsLog.add("история комнат: не удалось удалить старые настройки сессии")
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
        awaitWritesForTests {
            synchronized(lock) {
                cipher = testCipher
                writer = testWriter
                initialized = false
                readFailed = false
                lostKey = false
                clearPending = false
                _issue.value = null
                _entries.value = emptyList()
                _lastSession.value = null
                _loaded.value = false
            }
        }
    }

    internal fun awaitWritesForTests() = awaitWritesForTests {}

    private fun awaitWritesForTests(afterWrites: () -> Unit) {
        kotlinx.coroutines.runBlocking {
            val done = kotlinx.coroutines.CompletableDeferred<Unit>()
            writeQueue.send {
                afterWrites()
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
