package dev.trainchat.di

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.core.net.toUri
import dev.trainchat.data.SettingsStore
import dev.trainchat.data.shouldClearMovieName
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionResolver
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.media.mediaStoreRevision
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Выбор фильма и досчёт SHA-256 — вынесено из [appGraph], чтобы граф
 * зависимостей не разрастался логикой медиатеки.
 *
 * Живёт в app-scope: уход с экрана не отменяет вычисление имени/хеша.
 */
internal class MovieSelectionCoordinator(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val pickerProbeTokens: MovieProbeTokens,
    private val shaProbes: ShaProbeGuard,
    private val inspectFile: (suspend (Uri) -> MovieFileState?)? = null,
    private val restoreProbe: suspend (Uri, String?) -> MediaInfo? = { uri, name -> MediaProbe.probe(appContext, uri, name) },
    private val readSha: suspend (Uri) -> String? = { MediaProbe.sha256(appContext, it) },
) {
    private var selectionRequest = 0L
    private var restoreGeneration: Long? = null
    private var pickedGeneration: Long? = null
    private var pickerJob: Job? = null
    private var hashJob: Job? = null

    private fun cancelPreviousReads() {
        pickerJob?.cancel()
        hashJob?.cancel()
    }

    /**
     * Досчитать SHA-256 для фильма, выбранного из библиотеки, если хеша нет
     * (старая запись, прерванный probe, сбой чтения в прошлой сессии).
     * Имя и метаданные не трогаем — только хеш.
     */
    fun ensureMovieSha(uri: Uri, force: Boolean = false) {
        val key = uri.toString()
        // Только для записей библиотеки: SHA без имени создал бы в библиотеке
        // безымянную запись.
        val movie = mediaLibraryStore.movies.value.firstOrNull { it.uri == key } ?: return
        if (movie.sha256 != null && !force) return
        // Picker-probe того же файла уже считает SHA, да и повторный тап по
        // записи не должен запускать второй полный расчёт.
        if (pickerProbeTokens.isActive(key)) return
        val generation = MovieSelectionStore.generation.value
        val revision = movie.contentRevision
        if (shaProbes.isActive(key)) return
        scope.launch {
            // tryStart внутри корутины: отменённый scope не оставит URI
            // навсегда в guard.
            if (!shaProbes.tryStart(key)) return@launch
            hashJob = coroutineContext.job
            try {
                if (isCurrent(uri, generation)) MovieSelectionStore.setVerificationFailed(false)
                val sha = readSha(uri)
                if (!isCurrent(uri, generation) || !shaProbes.isValid(key) || pickerProbeTokens.isActive(key)) return@launch
                val latest = libraryMovie(key) ?: return@launch
                if (latest.addedAt != movie.addedAt || latest.contentRevision != revision) return@launch
                if (latest.sha256 != null && !force) return@launch
                MovieSelectionStore.setVerificationFailed(sha == null)
                if (sha == null) return@launch
                mediaLibraryStore.upsertInfo(uri, null, MediaInfo(sha256 = sha), contentRevision = revision)
                if (MovieSelectionStore.uri.value == uri) {
                    val current = MovieSelectionStore.info.value ?: MediaInfo()
                    MovieSelectionStore.setInfo(current.copy(sha256 = sha))
                }
            } finally {
                val stale = !isCurrent(uri, generation) ||
                    !shaProbes.isValid(key) ||
                    libraryMovie(key)?.contentRevision != revision
                shaProbes.finish(key)
                if (stale && MovieSelectionStore.uri.value == uri && SettingsStore.movieUri == key) ensureMovieSha(uri)
            }
        }
    }

    /** Явный выбор из библиотеки: сохраняет URI, ревизию и generation вместе. */
    fun selectLibraryMovie(uri: Uri, name: String?, info: MediaInfo?, contentRevision: String?) {
        val request = ++selectionRequest
        val key = uri.toString()
        if (libraryMovie(key)?.accessLost == true) {
            if (MovieSelectionStore.uri.value == uri) MovieSelectionStore.setAccessLost()
            scope.launch {
                mediaLibraryStore.refreshAccessState()
                if (request == selectionRequest && libraryMovie(key)?.accessLost == false) {
                    applyLibrarySelection(uri, name, info, contentRevision)
                }
            }
        } else {
            applyLibrarySelection(uri, name, info, contentRevision)
        }
    }

    private fun applyLibrarySelection(uri: Uri, name: String?, info: MediaInfo?, contentRevision: String?) {
        val key = uri.toString()
        // The provider may replace bytes without changing revision metadata when size and
        // timestamp match. A library selection is an explicit point where we can afford to
        // re-read the file: never publish a cached fingerprint while that probe is in flight.
        val selectedInfo = info?.copy(sha256 = null)
        mediaLibraryStore.setSelectedGrant(key)
        MovieSelectionStore.select(uri, name, selectedInfo, contentRevision)
        SettingsStore.saveMovie(key, MovieSelectionStore.name.value)
        cancelPreviousReads()
        mediaLibraryStore.upsertInfo(
            uri,
            name,
            selectedInfo,
            discardCachedHash = true,
            contentRevision = contentRevision,
        )
        // Invalidate an in-flight read from before this selection; its completion starts a
        // fresh read for the current selection instead of restoring the retired fingerprint.
        shaProbes.invalidate(key)
        ensureMovieSha(uri, force = true)
    }

    /** Новый результат сканирования для выбранного URI не должен оставлять старый SHA. */
    fun syncSelectedMovie(uri: Uri, name: String?, info: MediaInfo?, contentRevision: String?) {
        if (MovieSelectionStore.uri.value != uri) return
        val key = uri.toString()
        if (pickerProbeTokens.isActive(key)) return
        // A queued library observation may predate the picker clearing a stale
        // fingerprint, even if the provider reports the same revision.
        if (restoreGeneration == MovieSelectionStore.generation.value && info?.sha256 != null) return
        val picked = pickedGeneration == MovieSelectionStore.generation.value
        if (picked && info?.sha256 != null && libraryMovie(key)?.sha256 != info.sha256) return
        if (!name.isNullOrBlank() && name != MovieSelectionStore.name.value) {
            MovieSelectionStore.update(name, null)
            SettingsStore.movieName = name
        }
        val currentRevision = MovieSelectionStore.contentRevision.value
        if (contentRevision != currentRevision) {
            MovieSelectionStore.setContentRevision(contentRevision)
            MovieSelectionStore.update(null, info)
            if (info?.sha256 == null || contentRevision == null) {
                ensureMovieSha(uri, force = true)
            }
        } else if (info?.sha256 != null && MovieSelectionStore.info.value?.sha256 != info.sha256) {
            MovieSelectionStore.setInfo(MovieSelectionStore.info.value?.copy(sha256 = info.sha256) ?: info)
        } else if (info?.sha256 == null && MovieSelectionStore.info.value?.sha256 != null) {
            ensureMovieSha(uri, force = true)
        }
    }

    fun restoreLastMovie() {
        val key = SettingsStore.movieUri ?: return
        val uri = key.toUri()
        mediaLibraryStore.setSelectedGrant(key)
        scope.launch {
            if (!mediaLibraryStore.awaitReady()) return@launch
            val file = inspect(uri)
            if (MovieSelectionStore.uri.value != null || SettingsStore.movieUri != key) return@launch
            if (file == null) {
                forgetUnavailableMovie()
                return@launch
            }

            val previous = libraryMovie(key)
            val name = SettingsStore.movieName ?: previous?.name
            MovieSelectionStore.select(uri, name, contentRevision = file.revision)
            val generation = MovieSelectionStore.generation.value
            restoreGeneration = generation
            val metadata = restoreProbe(uri, name)
            if (!isCurrent(uri, generation) || pickerProbeTokens.isActive(key)) return@launch
            val unknownRevision = previous?.sha256 != null &&
                (file.revision == null || previous.contentRevision != file.revision)
            val changed = movieContentChanged(metadata, previous, file) || unknownRevision
            // A provider may preserve size and revision metadata across equal-length
            // replacement. Never publish a cached fingerprint on restore until the bytes
            // have been verified again for this process.
            val cachedMetadata = if (unknownRevision) metadata else mergeCachedInfo(metadata, previous, file)
            val info = cachedMetadata?.copy(sha256 = null)
            publish(uri, info, name ?: info?.name, changed || previous?.sha256 != null, file.revision)
            if (info?.sha256 == null) ensureMovieSha(uri, force = true)
        }
    }

    fun selectPickedMovie(uri: Uri, onSelected: () -> Unit = {}) {
        if (!scope.isActive) return
        selectionRequest++
        val key = uri.toString()
        val previous = selectionSnapshot()
        val token = pickerProbeTokens.next(key)
        val oldName = SettingsStore.movieName.takeUnless { shouldClearMovieName(SettingsStore.movieUri, key) }
        val previousBefore = libraryMovie(key)
        val fallbackKey = previous.uri?.toString()
        fallbackKey?.let(mediaLibraryStore::retainProbeGrant)
        mediaLibraryStore.retainProbeGrant(key)
        mediaLibraryStore.setSelectedGrant(key)
        MovieSelectionStore.select(uri, oldName, contentRevision = previousBefore?.contentRevision)
        SettingsStore.saveMovie(key, oldName)
        cancelPreviousReads()
        val generation = MovieSelectionStore.generation.value
        pickedGeneration = generation
        MovieSelectionStore.setProbing(true)

        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            pickerJob = coroutineContext.job
            try {
                mediaLibraryStore.takeReadGrant(uri)
                val file = inspect(uri)
                if (!isCurrentPicker(uri, generation, token)) return@launch
                if (file == null) {
                    restoreSelection(previous)
                    mediaLibraryStore.markAccessLost(key)
                    return@launch
                }

                val previousMovie = libraryMovie(key)
                var changed = false
                val resolver = MovieSelectionResolver(
                    probeMetadata = { value, name ->
                        val metadata = MediaProbe.probe(appContext, value, name)
                        val unknownRevision = previousMovie?.sha256 != null &&
                            (file.revision == null || previousMovie.contentRevision != file.revision)
                        changed = movieContentChanged(metadata, previousMovie, file) || unknownRevision
                        val merged = if (unknownRevision) metadata else mergeCachedInfo(metadata, previousMovie, file)
                        // Always verify bytes for a new picker grant instead of trusting a
                        // cached hash keyed only by unchanged provider metadata.
                        merged?.copy(sha256 = null)
                    },
                    probeSha256 = {
                        if (shaProbes.isActive(key)) null else readSha(it)
                    },
                )
                val info = resolver.resolve(uri, oldName) { metadata ->
                    if (!isCurrentPicker(uri, generation, token)) return@resolve false
                    shaProbes.invalidate(key)
                    publish(uri, metadata, metadata?.name ?: oldName, true, file.revision)
                    onSelected()
                    true
                }
                if (!isCurrentPicker(uri, generation, token)) return@launch

                val finalInfo = (if (changed) info else mergeCachedInfo(info, libraryMovie(key), file))?.let {
                    it.copy(sha256 = info?.sha256)
                }
                publish(uri, finalInfo, finalInfo?.name ?: oldName, finalInfo?.sha256 == null, file.revision)
                mediaLibraryStore.refreshAccessState()
            } finally {
                mediaLibraryStore.releaseProbeGrant(key)
                fallbackKey?.let(mediaLibraryStore::releaseProbeGrant)
                val current = isCurrentPicker(uri, generation, token)
                pickerProbeTokens.finish(key, token)
                if (current) MovieSelectionStore.setProbing(false)
                val selected = MovieSelectionStore.uri.value
                if (selected != null &&
                    SettingsStore.movieUri == selected.toString() &&
                    MovieSelectionStore.info.value?.sha256 == null
                ) {
                    ensureMovieSha(selected, force = true)
                }
            }
        }
    }

    private data class SelectionSnapshot(
        val uri: Uri?,
        val name: String?,
        val info: MediaInfo?,
        val contentRevision: String?,
    )

    private fun selectionSnapshot(): SelectionSnapshot = SelectionSnapshot(
        uri = MovieSelectionStore.uri.value,
        name = MovieSelectionStore.name.value,
        info = MovieSelectionStore.info.value,
        contentRevision = MovieSelectionStore.contentRevision.value,
    )

    private fun restoreSelection(snapshot: SelectionSnapshot) {
        val uri = snapshot.uri
        mediaLibraryStore.setSelectedGrant(uri?.toString())
        if (uri == null) {
            MovieSelectionStore.clear()
        } else {
            MovieSelectionStore.select(uri, snapshot.name, snapshot.info, snapshot.contentRevision)
            MovieSelectionStore.update(snapshot.name, snapshot.info, snapshot.contentRevision)
        }
        SettingsStore.saveMovie(uri?.toString(), snapshot.name)
    }

    private fun libraryMovie(key: String): LibraryMovie? = mediaLibraryStore.movies.value.firstOrNull { it.uri == key }

    private fun isCurrent(uri: Uri, generation: Long): Boolean = MovieSelectionStore.generation.value == generation &&
        MovieSelectionStore.uri.value == uri &&
        SettingsStore.movieUri == uri.toString()

    private fun isCurrentPicker(uri: Uri, generation: Long, token: Long): Boolean {
        val samePicker = pickerProbeTokens.isCurrent(uri.toString(), token)
        return samePicker && isCurrent(uri, generation)
    }

    private fun publish(uri: Uri, info: MediaInfo?, name: String?, changed: Boolean, revision: String?) {
        if (name != null) SettingsStore.movieName = name
        MovieSelectionStore.setContentRevision(revision)
        MovieSelectionStore.update(name = name, info = if (changed) info ?: MediaInfo() else info)
        mediaLibraryStore.upsertInfo(uri, name, info, discardCachedHash = changed, contentRevision = revision)
    }

    private fun forgetUnavailableMovie() {
        // The library entry owns its persisted grant; keep it until the entry is removed
        // or evicted. The lost access is recorded on the entry, not silently released here.
        mediaLibraryStore.markAccessLost(SettingsStore.movieUri)
        SettingsStore.saveMovie(null, null)
        MovieSelectionStore.clear()
        mediaLibraryStore.setSelectedGrant(null)
    }

    fun releaseGrantUnlessSelected(uri: String) {
        // Selection changes no longer release grants: retained library entries keep their
        // persisted SAF permissions until the entry itself is removed or safely evicted.
        if (MovieSelectionStore.uri.value?.toString() != uri) return
        if (libraryMovie(uri)?.accessLost == true) {
            MovieSelectionStore.setAccessLost()
            return
        }
        val generation = MovieSelectionStore.generation.value
        scope.launch {
            mediaLibraryStore.refreshAccessState()
            if (generation == MovieSelectionStore.generation.value && libraryMovie(uri)?.accessLost == true) {
                MovieSelectionStore.setAccessLost()
            }
        }
    }

    private suspend fun inspect(uri: Uri): MovieFileState? = inspectFile?.invoke(uri) ?: inspectDefault(uri)

    private suspend fun inspectDefault(uri: Uri): MovieFileState? = withContext(Dispatchers.IO) {
        try {
            val resolver = appContext.contentResolver
            val descriptor = resolver.openFileDescriptor(uri, "r") ?: return@withContext null
            val size = descriptor.use { it.statSize.takeIf { value -> value >= 0 } }
            val modifiedAt = runCatching {
                resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)
                    ?.use { cursor ->
                        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0).takeIf { it > 0 } else null
                    }
            }.getOrNull()
            val revision = if (uri.authority == MediaStore.AUTHORITY) {
                val columns = arrayOf(
                    MediaStore.Video.Media.DATE_MODIFIED,
                    MediaStore.Video.Media.GENERATION_MODIFIED,
                    MediaStore.Video.Media.SIZE,
                )
                runCatching {
                    resolver.query(uri, columns, null, null, null)?.use { cursor ->
                        if (!cursor.moveToFirst()) return@use null
                        mediaStoreRevision(
                            cursor.getLong(0).takeIf { it > 0 },
                            cursor.getLong(1).takeIf { it > 0 },
                            cursor.getLong(2).takeIf { it > 0 },
                        )
                    }
                }.getOrNull()
            } else {
                modifiedAt?.let { "d:$it|s:$size" }
            }
            MovieFileState(size, modifiedAt, revision)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

internal data class MovieFileState(val size: Long?, val modifiedAt: Long?, val revision: String? = null)

internal fun mergeCachedInfo(info: MediaInfo?, previous: LibraryMovie?, file: MovieFileState): MediaInfo? {
    if (previous == null || info?.sha256 != null) return info
    val knownSize = info?.sizeBytes ?: file.size
    if (movieContentChanged(info, previous, file)) return info
    val cachedSha = previous.sha256 ?: return info
    return (info ?: MediaInfo()).copy(
        name = info?.name ?: previous.name,
        sizeBytes = knownSize ?: previous.sizeBytes,
        durationMs = info?.durationMs ?: previous.durationMs,
        sha256 = cachedSha,
    )
}

private fun movieContentChanged(info: MediaInfo?, previous: LibraryMovie?, file: MovieFileState): Boolean {
    if (previous == null) return false
    val knownSize = info?.sizeBytes ?: file.size
    return (file.modifiedAt != null && previous.addedAt > 0 && file.modifiedAt > previous.addedAt) ||
        (knownSize != null && previous.sizeBytes != null && knownSize != previous.sizeBytes)
}
