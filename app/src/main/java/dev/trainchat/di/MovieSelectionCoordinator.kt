package dev.trainchat.di

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import dev.trainchat.data.SettingsStore
import dev.trainchat.data.shouldClearMovieName
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionResolver
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.media.mediaStoreRevision
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Выбор фильма и досчёт SHA-256 — вынесено из [AppGraph], чтобы граф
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
    private val readSha: suspend (Uri) -> String? = { MediaProbe.sha256(appContext, it) },
) {

    /**
     * Досчитать SHA-256 для фильма, выбранного из библиотеки, если хеша нет
     * (старая запись, прерванный probe, сбой чтения в прошлой сессии).
     * Имя и метаданные не трогаем — только хеш.
     */
    fun ensureMovieSha(uri: Uri, force: Boolean = false) {
        val key = uri.toString()
        // Только для записей библиотеки: SHA без имени создал бы в библиотеке
        // безымянную запись.
        val movie = MediaLibraryStore.movies.value.firstOrNull { it.uri == key } ?: return
        if (movie.sha256 != null && !force) return
        // Picker-probe того же файла уже считает SHA, да и повторный тап по
        // записи не должен запускать второй полный расчёт.
        if (pickerProbeTokens.isActive(key)) return
        val generation = MovieSelectionStore.generation.value
        val revision = movie.contentRevision
        scope.launch {
            // tryStart внутри корутины: отменённый scope не оставит URI
            // навсегда в guard.
            if (!shaProbes.tryStart(key)) return@launch
            try {
                val sha = readSha(uri) ?: return@launch
                if (!isCurrent(uri, generation) || !shaProbes.isValid(key) || pickerProbeTokens.isActive(key)) return@launch
                val latest = libraryMovie(key) ?: return@launch
                if (latest.addedAt != movie.addedAt || latest.contentRevision != revision) return@launch
                if (latest.sha256 != null && !force) return@launch
                MediaLibraryStore.upsertInfo(uri, null, MediaInfo(sha256 = sha), contentRevision = revision)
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
        val key = uri.toString()
        val retained = libraryMovie(key)
        if (retained?.accessLost == true) {
            MediaLibraryStore.refreshAccessState()
            if (libraryMovie(key)?.accessLost == true) {
                // Keep the previous selection intact; the library row offers a new grant.
                MovieSelectionStore.setAccessLost()
                return
            }
        }
        // The provider may replace bytes without changing revision metadata when size and
        // timestamp match. A library selection is an explicit point where we can afford to
        // re-read the file: never publish a cached fingerprint while that probe is in flight.
        val selectedInfo = info?.copy(sha256 = null)
        MovieSelectionStore.select(uri, name, selectedInfo, contentRevision)
        SettingsStore.movieUri = key
        if (name != null) SettingsStore.movieName = name
        MediaLibraryStore.upsertInfo(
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
        val currentRevision = MovieSelectionStore.contentRevision.value
        if (contentRevision != currentRevision) {
            MovieSelectionStore.setContentRevision(contentRevision)
            MovieSelectionStore.update(name, info)
            if (name != null) SettingsStore.movieName = name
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
        val uri = Uri.parse(key)
        scope.launch {
            MediaLibraryStore.loaded.first { it }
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
            val metadata = MediaProbe.probe(appContext, uri, name)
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

    fun selectPickedMovie(uri: Uri) {
        val key = uri.toString()
        val previous = selectionSnapshot()
        val token = pickerProbeTokens.next(key)
        val oldName = SettingsStore.movieName.takeUnless { shouldClearMovieName(SettingsStore.movieUri, key) }
        val previousBefore = libraryMovie(key)
        MovieSelectionStore.select(uri, oldName, contentRevision = previousBefore?.contentRevision)
        SettingsStore.movieName = oldName
        SettingsStore.movieUri = key
        val generation = MovieSelectionStore.generation.value
        MovieSelectionStore.setProbing(true)

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }
                MediaLibraryStore.refreshAccessState()
                val file = inspect(uri)
                if (!isCurrentPicker(uri, generation, token)) {
                    releaseUnretainedGrant(key)
                    return@launch
                }
                if (file == null) {
                    restoreSelection(previous)
                    MediaLibraryStore.markAccessLost(key)
                    releaseUnretainedGrant(key)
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
                    if (changed) shaProbes.invalidate(key)
                    publish(uri, metadata, metadata?.name ?: oldName, changed, file.revision)
                    true
                }
                if (!isCurrentPicker(uri, generation, token)) return@launch

                val finalInfo = (if (changed) info else mergeCachedInfo(info, libraryMovie(key), file))?.let {
                    it.copy(sha256 = info?.sha256)
                }
                publish(uri, finalInfo, finalInfo?.name ?: oldName, changed && finalInfo?.sha256 == null, file.revision)
                MediaLibraryStore.refreshAccessState()
            } finally {
                val current = isCurrentPicker(uri, generation, token)
                pickerProbeTokens.finish(key, token)
                if (current) MovieSelectionStore.setProbing(false)
                if (MovieSelectionStore.uri.value == uri &&
                    SettingsStore.movieUri == key &&
                    MovieSelectionStore.info.value?.sha256 == null
                ) {
                    ensureMovieSha(uri)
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
        if (uri == null) {
            MovieSelectionStore.clear()
        } else {
            MovieSelectionStore.select(uri, snapshot.name, snapshot.info, snapshot.contentRevision)
            MovieSelectionStore.update(snapshot.name, snapshot.info, snapshot.contentRevision)
        }
        SettingsStore.movieUri = uri?.toString()
        SettingsStore.movieName = snapshot.name
    }

    private fun releaseUnretainedGrant(key: String) {
        if (libraryMovie(key) == null) {
            releasePersistableGrant(key)
        }
    }

    private fun libraryMovie(key: String): LibraryMovie? = MediaLibraryStore.movies.value.firstOrNull { it.uri == key }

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
        MediaLibraryStore.upsertInfo(uri, name, info, discardCachedHash = changed, contentRevision = revision)
    }

    private fun forgetUnavailableMovie() {
        // The library entry owns its persisted grant; keep it until the entry is removed
        // or evicted. The lost access is recorded on the entry, not silently released here.
        MediaLibraryStore.markAccessLost(SettingsStore.movieUri)
        SettingsStore.movieUri = null
        SettingsStore.movieName = null
        MovieSelectionStore.clear()
        MovieSelectionStore.setAccessLost()
    }

    fun releaseGrantUnlessSelected(uri: String) {
        // Selection changes no longer release grants: retained library entries keep their
        // persisted SAF permissions until the entry itself is removed or safely evicted.
        MediaLibraryStore.refreshAccessState()
        if (libraryMovie(uri)?.accessLost == true) {
            MovieSelectionStore.setAccessLost()
        }
    }

    private fun releasePersistableGrant(uri: String?) {
        releasePersistableUriGrant(uri) { target, flags ->
            appContext.contentResolver.releasePersistableUriPermission(target, flags)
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

internal fun releasePersistableUriGrant(uri: String?, release: (Uri, Int) -> Unit) {
    if (uri == null) return
    try {
        release(Uri.parse(uri), Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: Exception) {
        // The picker grant may already have expired or been revoked by Android.
    }
}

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
