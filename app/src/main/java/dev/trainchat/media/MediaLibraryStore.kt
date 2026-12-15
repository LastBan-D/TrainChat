package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import dev.trainchat.proto.MediaInfo
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class LibraryMovie(
    val uri: String,
    val name: String,
    val durationMs: Long? = null,
    val sizeBytes: Long? = null,
    val addedAt: Long = 0L,
    val lastPlayedAt: Long? = null,
    val sha256: String? = null,
)

/**
 * Локальный реестр фильмов. Хранит только собственные URI, выбранные
 * пользователем через SAF/MediaStore; видео никуда не копируется.
 *
 * Один файл может быть доступен по нескольким URI (MediaStore
 * `content://media/...` и DocumentsProvider
 * `content://com.android.providers.media.documents/...`). Запись
 * идентифицируется содержимым, а не URI:
 * 1. `sha256`, если он уже посчитан;
 * 2. иначе пара (имя без регистра, размер);
 * 3. иначе URI (для записей без метаданных).
 * При слиянии приоритет у MediaStore-URI: он читается по обычному
 * runtime-разрешению и не зависит от выданного SAF-гранта.
 */
object MediaLibraryStore {

    private const val PREFS = "trainchat_library"
    private const val KEY = "movies_json"
    private const val MAX_ITEMS = 100

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var appContext: Context

    @Volatile
    private var initialized = false

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var persistQueue = Channel<List<LibraryMovie>>(Channel.CONFLATED)
    private var persistJob: Job? = null

    private val _movies = MutableStateFlow<List<LibraryMovie>>(emptyList())
    val movies: StateFlow<List<LibraryMovie>> = _movies.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        ensurePersistWorker()
        loadFromPreferences()
    }

    /** Production-вход: чтение SharedPreferences и JSON идёт только на IO. */
    fun initAsync(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        ensurePersistWorker()
        ioScope.launch {
            loadFromPreferences()
        }
    }

    @VisibleForTesting
    internal fun resetForTests() {
        persistJob?.cancel()
        persistQueue.close()
        ioScope.cancel()
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        persistQueue = Channel(Channel.CONFLATED)
        persistJob = null
        initialized = false
        _loaded.value = false
        _movies.value = emptyList()
    }

    private fun ensurePersistWorker() {
        if (persistJob != null) return
        persistJob = ioScope.launch {
            for (snapshot in persistQueue) {
                runCatching {
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit()
                        .putString(KEY, json.encodeToString(snapshot))
                        .commit()
                }
            }
        }
    }

    private fun loadFromPreferences() {
        val raw = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
        val stored = raw?.let {
            runCatching { json.decodeFromString<List<LibraryMovie>>(it) }.getOrDefault(emptyList())
        } ?: emptyList()
        // Одноразовая чистка уже сохранённых дублей (разные URI одного файла).
        val deduped = stored.fold(emptyList<LibraryMovie>()) { acc, movie -> mergeInto(acc, movie) }
        val ordered = deduped.sortedByDescending { it.lastPlayedAt ?: it.addedAt }.take(MAX_ITEMS)
        _movies.value = ordered
        _loaded.value = true
        if (ordered != stored) persist()
    }

    /**
     * Добавить одну запись. В приложении библиотека наполняется только
     * через [addAll] (сканирование MediaStore); этот метод используется
     * тестами и остаётся частью API хранилища.
     */
    @VisibleForTesting
    internal fun add(movie: LibraryMovie) {
        val normalized = movie.copy(
            addedAt = if (movie.addedAt > 0) movie.addedAt else System.currentTimeMillis(),
        )
        _movies.value = mergeInto(_movies.value, normalized)
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(MAX_ITEMS)
        persist()
    }

    fun addAll(movies: List<LibraryMovie>) {
        if (movies.isEmpty()) return
        var merged = _movies.value
        movies.forEach { merged = mergeInto(merged, it) }
        _movies.value = merged
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(MAX_ITEMS)
        persist()
    }

    fun markPlayed(uri: Uri, atMillis: Long = System.currentTimeMillis()) {
        val key = uri.toString()
        _movies.value = _movies.value.map {
            if (it.uri == key) it.copy(lastPlayedAt = atMillis) else it
        }.sortedByDescending { it.lastPlayedAt ?: it.addedAt }
        persist()
    }

    fun remove(uri: Uri) {
        val key = uri.toString()
        _movies.value = _movies.value.filterNot { it.uri == key }
        persist()
    }

    fun upsertInfo(uri: Uri, name: String?, info: MediaInfo?, discardCachedHash: Boolean = false) {
        val key = uri.toString()
        val existing = _movies.value.firstOrNull { it.uri == key }
        val newSha = info?.sha256?.trim()?.lowercase(Locale.ROOT)
        // Тот же файл уже может быть в списке под другим URI: не затираем
        // его хорошее имя именем-заглушкой из пути документа.
        val knownName = existing?.name ?: _movies.value.firstOrNull {
            newSha != null &&
                !newSha.isBlank() &&
                it.sha256?.trim()?.lowercase(Locale.ROOT) == newSha
        }?.name
        val addedAt = existing?.addedAt?.takeIf { it > 0 && !discardCachedHash }
            ?: System.currentTimeMillis()
        val incoming = LibraryMovie(
            uri = key,
            // null/пусто — имя неизвестно (сбой probe): не затираем прежнее
            // хорошее имя заглушкой.
            name = name?.takeIf { it.isNotBlank() }
                ?: knownName
                ?: uri.lastPathSegment
                ?: "Фильм",
            durationMs = info?.durationMs ?: existing?.durationMs,
            sizeBytes = info?.sizeBytes ?: existing?.sizeBytes,
            addedAt = addedAt,
            lastPlayedAt = existing?.lastPlayedAt,
            sha256 = info?.sha256 ?: existing?.sha256?.takeUnless { discardCachedHash },
        )
        val movies = if (discardCachedHash || (newSha != null && existing?.sha256 != newSha)) {
            _movies.value.filterNot { it.uri == key }
        } else {
            _movies.value
        }
        // При подтверждённой смене содержимого нет оснований склеивать его
        // с прежней записью только по совпадению имени и размера.
        val updated = if (discardCachedHash) movies + incoming else mergeInto(movies, incoming)
        _movies.value = updated
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(MAX_ITEMS)
        persist()
    }

    /** Ключ содержимого: sha256 → (имя, размер) → URI. */
    @VisibleForTesting
    internal fun identityOf(movie: LibraryMovie): String {
        val sha = movie.sha256?.trim()?.lowercase(Locale.ROOT)
        if (!sha.isNullOrEmpty()) return "sha:$sha"
        val size = movie.sizeBytes
        if (size != null && size > 0) return "file:${normalizedName(movie.name)}|$size"
        return "uri:${movie.uri}"
    }

    private fun normalizedName(name: String): String = name.trim().lowercase(Locale.ROOT)

    private fun shaOrNull(movie: LibraryMovie): String? = movie.sha256?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    /**
     * Две записи описывают один файл, если совпал хотя бы один известный
     * признак содержимого. Если у обеих есть sha256 и они разные — это
     * разные файлы, даже при одинаковом имени и размере.
     */
    private fun canMerge(a: LibraryMovie, b: LibraryMovie): Boolean {
        if (a.uri == b.uri) return true
        val shaA = shaOrNull(a)
        val shaB = shaOrNull(b)
        if (shaA != null && shaB != null) return shaA == shaB
        if (shaA != null || shaB != null) {
            // Один хеш известен, второй нет: сверяем по имени+размеру; при
            // совпадении это почти наверняка тот же файл (разные URI).
            return sameNameAndSize(a, b)
        }
        return sameNameAndSize(a, b)
    }

    private fun sameNameAndSize(a: LibraryMovie, b: LibraryMovie): Boolean {
        if (a.sizeBytes == null || b.sizeBytes == null) return false
        if (a.sizeBytes <= 0 || a.sizeBytes != b.sizeBytes) return false
        return normalizedName(a.name) == normalizedName(b.name)
    }

    private fun mergeInto(list: List<LibraryMovie>, incoming: LibraryMovie): List<LibraryMovie> {
        val matches = list.filter { canMerge(it, incoming) }
        if (matches.isEmpty()) return list + incoming
        // Сначала старые записи (их URI предпочтительнее), затем новая.
        val merged = matches.fold(incoming) { acc, old -> mergePair(old, acc) }
        return list.filterNot { canMerge(it, incoming) } + merged
    }

    private fun mergePair(old: LibraryMovie, new: LibraryMovie): LibraryMovie {
        val sha = when {
            shaOrNull(old) != null && shaOrNull(new) != null -> shaOrNull(old)
            else -> shaOrNull(new) ?: shaOrNull(old)
        }
        val addedAt = when {
            old.addedAt > 0 && new.addedAt > 0 -> minOf(old.addedAt, new.addedAt)
            old.addedAt > 0 -> old.addedAt
            else -> new.addedAt
        }
        val lastPlayedAt = listOfNotNull(old.lastPlayedAt, new.lastPlayedAt).maxOrNull()
        return LibraryMovie(
            uri = preferredUri(old.uri, new.uri),
            name = new.name.takeIf { it.isNotBlank() } ?: old.name,
            durationMs = new.durationMs ?: old.durationMs,
            sizeBytes = new.sizeBytes ?: old.sizeBytes,
            addedAt = addedAt,
            lastPlayedAt = lastPlayedAt,
            sha256 = sha,
        )
    }

    private fun isMediaStoreUri(uri: String): Boolean = uri.startsWith("content://media/")

    private fun preferredUri(a: String, b: String): String = when {
        a == b -> a
        isMediaStoreUri(a) && !isMediaStoreUri(b) -> a
        !isMediaStoreUri(a) && isMediaStoreUri(b) -> b
        else -> a
    }

    private fun persist() {
        if (!initialized) return
        persistQueue.trySend(_movies.value.toList())
    }
}

fun LibraryMovie.asUri(): Uri = uri.toUri()
