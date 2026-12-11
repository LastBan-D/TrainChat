package dev.trainchat.media

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 */
object MediaLibraryStore {

    private const val PREFS = "trainchat_library"
    private const val KEY = "movies_json"
    private const val MAX_ITEMS = 100

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var appContext: Context
    private var initialized = false

    private val _movies = MutableStateFlow<List<LibraryMovie>>(emptyList())
    val movies: StateFlow<List<LibraryMovie>> = _movies.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        val raw = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
        _movies.value = raw?.let {
            runCatching { json.decodeFromString<List<LibraryMovie>>(it) }.getOrDefault(emptyList())
        } ?: emptyList()
    }

    fun add(movie: LibraryMovie) {
        val normalized = movie.copy(
            addedAt = if (movie.addedAt > 0) movie.addedAt else System.currentTimeMillis(),
        )
        val updated = (_movies.value.filterNot { it.uri == normalized.uri } + normalized)
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(MAX_ITEMS)
        _movies.value = updated
        persist()
    }

    fun addAll(movies: List<LibraryMovie>) {
        if (movies.isEmpty()) return
        val byUri = _movies.value.associateBy { it.uri }.toMutableMap()
        movies.forEach { movie ->
            byUri[movie.uri] = byUri[movie.uri]?.copy(
                durationMs = movie.durationMs ?: byUri[movie.uri]?.durationMs,
                sizeBytes = movie.sizeBytes ?: byUri[movie.uri]?.sizeBytes,
            ) ?: movie
        }
        _movies.value = byUri.values
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(MAX_ITEMS)
        persist()
    }

    fun markPlayed(uri: Uri, atMillis: Long = System.currentTimeMillis()) {
        _movies.value = _movies.value.map {
            if (it.uri == uri.toString()) it.copy(lastPlayedAt = atMillis) else it
        }.sortedByDescending { it.lastPlayedAt ?: it.addedAt }
        persist()
    }

    fun remove(uri: Uri) {
        _movies.value = _movies.value.filterNot { it.uri == uri.toString() }
        persist()
    }

    fun upsertInfo(uri: Uri, name: String?, info: MediaInfo?) {
        val existing = _movies.value.firstOrNull { it.uri == uri.toString() }
        if (existing == null) {
            add(
                LibraryMovie(
                    uri = uri.toString(),
                    name = name ?: uri.lastPathSegment ?: "Фильм",
                    durationMs = info?.durationMs,
                    sizeBytes = info?.sizeBytes,
                    sha256 = info?.sha256,
                ),
            )
        } else {
            _movies.value = _movies.value.map {
                if (it.uri == uri.toString()) {
                    it.copy(
                        // null — имя неизвестно (сбой probe): не затираем прежнее
                        // хорошее имя заглушкой.
                        name = name ?: it.name,
                        durationMs = info?.durationMs ?: it.durationMs,
                        sizeBytes = info?.sizeBytes ?: it.sizeBytes,
                        sha256 = info?.sha256 ?: it.sha256,
                    )
                } else {
                    it
                }
            }
            persist()
        }
    }

    private fun persist() {
        if (!initialized) return
        runCatching {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY, json.encodeToString(_movies.value))
                .apply()
        }
    }
}

fun LibraryMovie.asUri(): Uri = uri.toUri()
