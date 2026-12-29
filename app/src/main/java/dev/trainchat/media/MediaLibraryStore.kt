package dev.trainchat.media

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.core.net.toUri
import dev.trainchat.data.commitChanges
import dev.trainchat.proto.MediaInfo
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
    /** Provider revision/modification marker captured at scan time; null means revalidate bytes. */
    val contentRevision: String? = null,
    /** A retained SAF entry whose persisted read grant is no longer held by the app. */
    val accessLost: Boolean = false,
    val fallbackName: Boolean = false,
)

sealed interface MediaLibraryLoadState {
    data object NotStarted : MediaLibraryLoadState
    data object Loading : MediaLibraryLoadState
    data object Ready : MediaLibraryLoadState
    data class Failed(val error: Throwable) : MediaLibraryLoadState
}

/**
 * Локальный реестр фильмов. Хранит только собственные URI, выбранные
 * пользователем через SAF/MediaStore; видео никуда не копируется.
 *
 * Один файл может быть доступен по нескольким URI (MediaStore
 * `content://media/...` и DocumentsProvider
 * `content://com.android.providers.media.documents/...`). Запись
 * идентифицируется URI. Разные URI объединяются только при совпадении
 * вычисленного SHA-256: имя и размер недостаточны, поскольку разные файлы
 * могут иметь одинаковые метаданные.
 * При слиянии приоритет у MediaStore-URI: он читается по обычному
 * runtime-разрешению и не зависит от выданного SAF-гранта.
 */
class MediaLibraryStore internal constructor() {

    private companion object {
        private const val PREFS = "trainchat_library"
        private const val KEY = "movies_json"
        private const val MAX_ITEMS = 100
    }

    private val json = Json { ignoreUnknownKeys = true }
    private lateinit var appContext: Context

    @Volatile
    private var initialized = false
    private var initEpoch = 0

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _loadState = MutableStateFlow<MediaLibraryLoadState>(MediaLibraryLoadState.NotStarted)
    val loadState: StateFlow<MediaLibraryLoadState> = _loadState.asStateFlow()

    private var ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var persistQueue = Channel<List<LibraryMovie>>(Channel.CONFLATED)
    private var persistJob: Job? = null
    private var grantQueue = Channel<() -> Unit>(Channel.UNLIMITED)
    private var grantJob: Job? = null
    private val protectedGrants = mutableSetOf<String>()
    private var persistedReads: Set<String>? = null

    private val _movies = MutableStateFlow<List<LibraryMovie>>(emptyList())
    val movies: StateFlow<List<LibraryMovie>> = _movies.asStateFlow()

    private var selectedGrantUri: String? = null
    private val probingGrantUris = mutableMapOf<String, Int>()

    @VisibleForTesting
    @Suppress("TooGenericExceptionCaught") // Preference providers can throw platform-specific exceptions; keep initialization retryable.
    fun init(context: Context) {
        if (initialized) return
        val epoch = ++initEpoch
        initialized = true
        appContext = context.applicationContext
        _loadState.value = MediaLibraryLoadState.Loading
        _loaded.value = false
        ensurePersistWorker()
        try {
            loadFromPreferences()
            runBlocking { refreshAccessState() }
            finishInitialization(epoch)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            failInitialization(epoch, cancelled)
            throw cancelled
        } catch (error: Exception) {
            failInitialization(epoch, error)
        }
    }

    /** Production-вход: чтение SharedPreferences и JSON идёт только на IO. */
    @Synchronized
    @Suppress("TooGenericExceptionCaught") // Preference providers can throw platform-specific exceptions; keep initialization retryable.
    fun initAsync(context: Context, restoredSelection: String? = null) {
        if (initialized) return
        val epoch = ++initEpoch
        appContext = context.applicationContext
        selectedGrantUri = restoredSelection
        initialized = true
        _loadState.value = MediaLibraryLoadState.Loading
        _loaded.value = false
        ensurePersistWorker()
        ioScope.launch {
            try {
                loadFromPreferences()
                refreshAccessState()
                finishInitialization(epoch)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                failInitialization(epoch, cancelled)
                throw cancelled
            } catch (error: Exception) {
                failInitialization(epoch, error)
            }
        }
    }

    @Synchronized
    fun retryLoad() {
        if (_loadState.value is MediaLibraryLoadState.Failed) initAsync(appContext, selectedGrantUri)
        if (_saveFailed.value) persist()
    }

    private val _saveFailed = MutableStateFlow(false)
    val saveFailed = _saveFailed.asStateFlow()

    suspend fun awaitReady(): Boolean = loadState.first {
        it is MediaLibraryLoadState.Ready || it is MediaLibraryLoadState.Failed
    } is MediaLibraryLoadState.Ready

    @VisibleForTesting
    @Synchronized
    internal fun resetForTests() {
        persistJob?.cancel()
        persistQueue.close()
        grantQueue.close()
        ioScope.cancel()
        initEpoch += 1
        ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        persistQueue = Channel(Channel.CONFLATED)
        grantQueue = Channel(Channel.UNLIMITED)
        persistJob = null
        grantJob = null
        protectedGrants.clear()
        _saveFailed.value = false
        persistedReads = null
        initialized = false
        _loadState.value = MediaLibraryLoadState.NotStarted
        selectedGrantUri = null
        probingGrantUris.clear()
        _loaded.value = false
        _movies.value = emptyList()
    }

    @Synchronized
    private fun finishInitialization(epoch: Int) {
        if (epoch != initEpoch) return
        initialized = true
        _loaded.value = true
        _loadState.value = MediaLibraryLoadState.Ready
    }

    @Synchronized
    private fun failInitialization(epoch: Int, error: Throwable) {
        if (epoch != initEpoch) return
        initialized = false
        _loaded.value = false
        _loadState.value = MediaLibraryLoadState.Failed(error)
    }

    private fun ensurePersistWorker() {
        if (persistJob != null) return
        val grants = grantQueue
        grantJob = ioScope.launch {
            for (operation in grants) operation()
        }
        persistJob = ioScope.launch {
            for (snapshot in persistQueue) {
                val current = synchronized(this@MediaLibraryStore) {
                    (snapshot == _movies.value).also { active ->
                        if (active) protectedGrants.addAll(snapshot.map { it.uri })
                    }
                }
                if (!current) continue
                val written = runCatching {
                    appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .commitChanges { putString(KEY, json.encodeToString(snapshot)) }
                }.getOrDefault(false)
                _saveFailed.value = !written
                if (written) {
                    synchronized(this@MediaLibraryStore) {
                        val retained = snapshot.map { it.uri }.toSet()
                        val dropped = protectedGrants - retained
                        protectedGrants.retainAll(retained)
                        dropped.forEach(::releaseUnownedGrant)
                    }
                }
            }
        }
    }

    @Synchronized
    private fun loadFromPreferences() {
        val raw = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
        val stored = raw?.let {
            json.decodeFromString<List<LibraryMovie>>(it)
        } ?: emptyList()
        // Сливаем только записи с подтверждённым одинаковым содержимым.
        val deduped = stored.fold(emptyList<LibraryMovie>()) { acc, movie -> mergeInto(acc, movie) }
        val ordered = deduped.sortedByDescending { it.lastPlayedAt ?: it.addedAt }.take(MAX_ITEMS)
        val dropped = stored.map { it.uri }.toSet() - ordered.map { it.uri }.toSet()
        protectedGrants.addAll(stored.map { it.uri })
        _movies.value = ordered
        dropped.forEach(::releaseUnownedGrant)
        if (ordered != stored) persist()
    }

    /** A durable non-MediaStore entry needs its own persisted read grant. */
    private fun isSafUri(uri: String): Boolean = uri.startsWith("content://") && !isMediaStoreUri(uri)

    private fun persistedReadUris(): Set<String>? = runCatching {
        appContext.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .mapTo(mutableSetOf()) { it.uri.toString() }
    }.getOrNull()

    @VisibleForTesting
    suspend fun hasPersistedAccess(uri: String): Boolean {
        if (!isSafUri(uri)) return true
        if (!initialized) return true
        return onGrantWorker { persistedReadUris()?.contains(uri) == true }
    }

    /** Reflects lost or newly granted persisted SAF permissions in retained library entries. */
    suspend fun refreshAccessState() {
        if (!initialized) return
        onGrantWorker { persistedReadUris()?.let(::publishReadGrants) }
    }

    /**
     * The same worker acquires and releases grants, so a pick can reacquire its grant
     * even if an earlier eviction has already started releasing it.
     */
    internal suspend fun takeReadGrant(uri: Uri) {
        if (!initialized || !isSafUri(uri.toString())) return
        onGrantWorker {
            runCatching { appContext.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            persistedReadUris()?.let(::publishReadGrants)
        }
    }

    private suspend fun <T> onGrantWorker(operation: () -> T): T {
        val result = CompletableDeferred<Result<T>>(grantJob)
        val sent = grantQueue.trySend {
            if (result.isActive) {
                result.complete(runCatching(operation))
            }
        }
        if (sent.isFailure) result.cancel()
        return result.await().getOrThrow()
    }

    @Synchronized
    private fun publishReadGrants(granted: Set<String>) {
        persistedReads = granted
        var changed = false
        val changedUris = mutableListOf<Uri>()
        val updated = _movies.value.map { movie ->
            if (!isSafUri(movie.uri)) {
                movie
            } else {
                val lost = movie.uri !in granted
                if (lost == movie.accessLost) {
                    movie
                } else {
                    changed = true
                    changedUris += movie.asUri()
                    movie.copy(accessLost = lost)
                }
            }
        }
        if (changed) {
            _movies.value = updated
            changedUris.forEach { ThumbnailLoader.invalidate(it) }
            persist()
        }
    }

    @Synchronized
    fun markAccessLost(uri: String?) {
        if (uri == null) return
        var changed = false
        val updated = _movies.value.map { movie ->
            if (movie.uri == uri && !movie.accessLost) {
                changed = true
                movie.copy(accessLost = true)
            } else {
                movie
            }
        }
        if (changed) {
            _movies.value = updated
            ThumbnailLoader.invalidate(uri.toUri())
            persist()
        }
    }

    private fun thumbnailInputsChanged(old: LibraryMovie, incoming: LibraryMovie): Boolean = old.sha256 != incoming.sha256 ||
        old.contentRevision != incoming.contentRevision ||
        old.sizeBytes != incoming.sizeBytes ||
        old.accessLost != incoming.accessLost

    @Synchronized
    internal fun setSelectedGrant(uri: String?) {
        val previous = selectedGrantUri
        selectedGrantUri = uri
        if (previous != null) releaseUnownedGrant(previous)
    }

    @Synchronized
    internal fun retainProbeGrant(uri: String) {
        probingGrantUris[uri] = (probingGrantUris[uri] ?: 0) + 1
    }

    @Synchronized
    internal fun releaseProbeGrant(uri: String) {
        val remaining = (probingGrantUris[uri] ?: return) - 1
        if (remaining > 0) probingGrantUris[uri] = remaining else probingGrantUris.remove(uri)
        releaseUnownedGrant(uri)
    }

    private fun ownsGrant(uri: String): Boolean = uri == selectedGrantUri ||
        uri in protectedGrants ||
        uri in probingGrantUris ||
        _movies.value.any { it.uri == uri }

    // Both checks use the store monitor, but the platform call runs outside it.
    private fun releaseUnownedGrant(uri: String) {
        if (!initialized || !isSafUri(uri)) return
        if (ownsGrant(uri)) return
        grantQueue.trySend {
            if (synchronized(this) { !ownsGrant(uri) }) {
                releasePersistableUriGrant(uri) { target, flags ->
                    appContext.contentResolver.releasePersistableUriPermission(target, flags)
                }
                persistedReadUris()?.let(::publishReadGrants)
            }
        }
    }

    /** A dropped entry releases its grant after the last selection or probe lets it go. */
    private fun commitMovies(movies: List<LibraryMovie>) {
        if (_loadState.value is MediaLibraryLoadState.Failed) return
        val previousMovies = _movies.value
        val previous = previousMovies.map { it.uri }.toSet()
        val next = movies
            .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
            .take(MAX_ITEMS)
        val retained = next.map { it.uri }.toSet()
        val beforeByUri = previousMovies.associateBy { it.uri }
        next.forEach { movie ->
            val old = beforeByUri[movie.uri]
            if (old != null && thumbnailInputsChanged(old, movie)) {
                ThumbnailLoader.invalidate(movie.asUri())
            }
        }
        (previous - retained).forEach { ThumbnailLoader.invalidate(it.toUri()) }
        _movies.value = next
        persist()
        (previous - retained).forEach(::releaseUnownedGrant)
    }

    /**
     * Добавить одну запись. В приложении библиотека наполняется только
     * через [addAll] (сканирование MediaStore); этот метод используется
     * тестами и остаётся частью API хранилища.
     */
    @VisibleForTesting
    @Synchronized
    internal fun add(movie: LibraryMovie) {
        val normalized = movie.copy(
            addedAt = if (movie.addedAt > 0) movie.addedAt else System.currentTimeMillis(),
        )
        commitMovies(mergeInto(_movies.value, normalized))
    }

    @Synchronized
    fun addAll(movies: List<LibraryMovie>) {
        if (movies.isEmpty()) return
        var merged = _movies.value
        movies.forEach { merged = mergeInto(merged, it) }
        commitMovies(merged)
    }

    @Synchronized
    internal fun reconcileScan(found: List<LibraryMovie>, staleUris: Set<String>) {
        val accessible = found.filter { isMediaStoreUri(it.uri) && !it.accessLost }.mapTo(mutableSetOf()) { it.uri }
        var merged = _movies.value.filterNot { it.uri in staleUris }.map {
            if (it.accessLost && it.uri in accessible) it.copy(accessLost = false) else it
        }
        found.forEach { merged = mergeInto(merged, it) }
        commitMovies(merged)
    }

    @Synchronized
    fun markPlayed(uri: Uri, atMillis: Long = System.currentTimeMillis()) {
        val key = uri.toString()
        val updated = _movies.value.map {
            if (it.uri == key) it.copy(lastPlayedAt = atMillis) else it
        }.sortedByDescending { it.lastPlayedAt ?: it.addedAt }
        commitMovies(updated)
    }

    @Synchronized
    fun remove(uri: Uri) {
        val key = uri.toString()
        commitMovies(_movies.value.filterNot { it.uri == key })
    }

    @Synchronized
    fun upsertInfo(
        uri: Uri,
        name: String?,
        info: MediaInfo?,
        discardCachedHash: Boolean = false,
        contentRevision: String? = null,
    ) {
        val key = uri.toString()
        val existing = _movies.value.firstOrNull { it.uri == key }
        val newSha = info?.sha256?.trim()?.lowercase(Locale.ROOT)
        val revision = contentRevision ?: existing?.contentRevision
        val revisionChanged = contentRevision != null &&
            existing?.contentRevision != null &&
            existing.contentRevision != contentRevision
        val discard = discardCachedHash || revisionChanged
        // Тот же файл уже может быть в списке под другим URI: не затираем
        // его хорошее имя именем-заглушкой из пути документа.
        val knownName = existing?.name ?: _movies.value.firstOrNull {
            newSha != null &&
                !newSha.isBlank() &&
                it.sha256?.trim()?.lowercase(Locale.ROOT) == newSha
        }?.name
        val addedAt = existing?.addedAt?.takeIf { it > 0 } ?: System.currentTimeMillis()
        val incoming = LibraryMovie(
            uri = key,
            // null/пусто — имя неизвестно (сбой probe): не затираем прежнее
            // хорошее имя заглушкой.
            name = name?.takeIf { it.isNotBlank() }
                ?: knownName
                ?: uri.lastPathSegment
                ?: appContext.getString(dev.trainchat.R.string.common_video_name),
            durationMs = info?.durationMs ?: existing?.durationMs,
            sizeBytes = info?.sizeBytes ?: existing?.sizeBytes,
            addedAt = addedAt,
            lastPlayedAt = existing?.lastPlayedAt,
            sha256 = info?.sha256 ?: existing?.sha256?.takeUnless { discard },
            contentRevision = revision,
            accessLost = isSafUri(key) && persistedReads?.contains(key) != true && existing?.accessLost == true,
        )
        val movies = if (discard || (newSha != null && existing?.sha256 != newSha)) {
            _movies.value.filterNot { it.uri == key }
        } else {
            _movies.value
        }
        // При подтверждённой смене содержимого нет оснований склеивать его
        // с прежней записью только по совпадению имени и размера.
        val updated = if (discard) movies + incoming else mergeInto(movies, incoming)
        commitMovies(updated)
    }

    /** Ключ подтверждённого содержимого; без SHA записи различаются по URI. */
    @VisibleForTesting
    internal fun identityOf(movie: LibraryMovie): String {
        val sha = movie.sha256?.trim()?.lowercase(Locale.ROOT)
        if (!sha.isNullOrEmpty()) return "sha:$sha"
        return "uri:${movie.uri}"
    }

    private fun shaOrNull(movie: LibraryMovie): String? = movie.sha256?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }

    /**
     * Разные URI описывают один файл только при совпадении SHA-256.
     * Имя и размер служат подсказками, но не подтверждают идентичность.
     */
    private fun canMerge(a: LibraryMovie, b: LibraryMovie): Boolean {
        if (a.uri == b.uri) return true
        val shaA = shaOrNull(a)
        val shaB = shaOrNull(b)
        return shaA != null && shaA == shaB
    }

    private fun contentChanged(old: LibraryMovie, incoming: LibraryMovie): Boolean {
        if (old.uri != incoming.uri) return false
        val revisionChanged = old.contentRevision != null &&
            incoming.contentRevision != null &&
            old.contentRevision != incoming.contentRevision
        val sizeChanged = old.sizeBytes != null &&
            incoming.sizeBytes != null &&
            old.sizeBytes != incoming.sizeBytes
        val durationChanged = old.durationMs != null &&
            incoming.durationMs != null &&
            old.durationMs != incoming.durationMs
        val metadataUnknown = old.contentRevision == null || incoming.contentRevision == null
        return revisionChanged || sizeChanged || (metadataUnknown && durationChanged)
    }

    private fun mergeInto(list: List<LibraryMovie>, incoming: LibraryMovie): List<LibraryMovie> {
        val previous = list.firstOrNull { it.uri == incoming.uri }
        val changed = previous != null && contentChanged(previous, incoming)
        val base = if (changed) {
            list.map { item ->
                if (item.uri == incoming.uri) {
                    item.copy(
                        sha256 = null,
                        contentRevision = incoming.contentRevision,
                        sizeBytes = incoming.sizeBytes ?: item.sizeBytes,
                        durationMs = incoming.durationMs ?: item.durationMs,
                    )
                } else {
                    item
                }
            }
        } else {
            list
        }
        val matches = base.filter { canMerge(it, incoming) }
        if (matches.isEmpty()) return base + incoming
        // Сначала старые записи (их URI предпочтительнее), затем новая.
        val merged = matches.fold(incoming) { acc, old -> mergePair(old, acc) }
        return base.filterNot { canMerge(it, incoming) } + merged
    }

    private fun mergePair(old: LibraryMovie, new: LibraryMovie): LibraryMovie {
        val sameUri = old.uri == new.uri
        val keepOldHash = !sameUri ||
            old.contentRevision == null ||
            new.contentRevision == null ||
            old.contentRevision == new.contentRevision
        val sha = when {
            !keepOldHash -> null
            shaOrNull(old) != null && shaOrNull(new) != null -> shaOrNull(old)
            else -> shaOrNull(new) ?: shaOrNull(old)
        }
        val addedAt = when {
            old.addedAt > 0 && new.addedAt > 0 -> minOf(old.addedAt, new.addedAt)
            old.addedAt > 0 -> old.addedAt
            else -> new.addedAt
        }
        val lastPlayedAt = listOfNotNull(old.lastPlayedAt, new.lastPlayedAt).maxOrNull()
        val uri = accessibleUri(old, new)
        val revision = if (uri == old.uri) old.contentRevision else new.contentRevision
        val named = if (new.name.isBlank() || (new.fallbackName && old.name.isNotBlank())) old else new
        return LibraryMovie(
            uri = uri,
            name = named.name,
            fallbackName = named.fallbackName,
            durationMs = new.durationMs ?: old.durationMs,
            sizeBytes = new.sizeBytes ?: old.sizeBytes,
            addedAt = addedAt,
            lastPlayedAt = lastPlayedAt,
            sha256 = sha,
            contentRevision = revision,
            accessLost = when (uri) {
                old.uri -> old.accessLost
                new.uri -> new.accessLost
                else -> false
            },
        )
    }

    private fun isMediaStoreUri(uri: String): Boolean = uri.startsWith("content://media/")

    private fun accessibleUri(old: LibraryMovie, new: LibraryMovie): String = when {
        old.accessLost != new.accessLost -> if (old.accessLost) new.uri else old.uri
        new.uri == selectedGrantUri && persistedReads?.contains(new.uri) == true -> new.uri
        else -> preferredUri(old.uri, new.uri)
    }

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

internal fun releasePersistableUriGrant(uri: String?, release: (Uri, Int) -> Unit) {
    if (uri == null) return
    try {
        release(uri.toUri(), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: Exception) {
        // Android may already have revoked the picker grant.
    }
}

/** Shared process instance. */
val mediaLibraryStore = MediaLibraryStore()
