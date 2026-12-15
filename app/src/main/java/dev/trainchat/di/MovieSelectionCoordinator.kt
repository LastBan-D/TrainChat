package dev.trainchat.di

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import dev.trainchat.data.SettingsStore
import dev.trainchat.data.shouldClearMovieName
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionResolver
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.ShaProbeGuard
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
    private val readSha: suspend (Uri) -> String? = { MediaProbe.sha256(appContext, it) },
) {

    /**
     * Досчитать SHA-256 для фильма, выбранного из библиотеки, если хеша нет
     * (старая запись, прерванный probe, сбой чтения в прошлой сессии).
     * Имя и метаданные не трогаем — только хеш.
     */
    fun ensureMovieSha(uri: Uri) {
        val key = uri.toString()
        // Только для записей библиотеки: SHA без имени создал бы в библиотеке
        // безымянную запись.
        val movie = MediaLibraryStore.movies.value.firstOrNull { it.uri == key } ?: return
        if (movie.sha256 != null) return
        // Picker-probe того же файла уже считает SHA, да и повторный тап по
        // записи не должен запускать второй полный расчёт.
        if (pickerProbeTokens.isActive(key)) return
        val generation = MovieSelectionStore.generation.value
        scope.launch {
            // tryStart внутри корутины: отменённый scope не оставит URI
            // навсегда в guard.
            if (!shaProbes.tryStart(key)) return@launch
            try {
                val sha = readSha(uri) ?: return@launch
                if (!isCurrent(uri, generation) || !shaProbes.isValid(key) || pickerProbeTokens.isActive(key)) return@launch
                val latest = libraryMovie(key) ?: return@launch
                if (latest.addedAt != movie.addedAt || latest.sha256 != null) return@launch
                MediaLibraryStore.upsertInfo(uri, null, MediaInfo(sha256 = sha))
                val current = MovieSelectionStore.info.value ?: MediaInfo()
                MovieSelectionStore.setInfo(current.copy(sha256 = sha))
            } finally {
                val stale = !isCurrent(uri, generation) || !shaProbes.isValid(key)
                shaProbes.finish(key)
                if (stale && MovieSelectionStore.uri.value == uri && SettingsStore.movieUri == key) ensureMovieSha(uri)
            }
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

            val name = SettingsStore.movieName
            MovieSelectionStore.select(uri, name)
            val generation = MovieSelectionStore.generation.value
            val previous = libraryMovie(key)
            val metadata = MediaProbe.probe(appContext, uri, name)
            if (!isCurrent(uri, generation) || pickerProbeTokens.isActive(key)) return@launch
            val changed = movieContentChanged(metadata, previous, file)
            val info = mergeCachedInfo(metadata, previous, file)
            publish(uri, info, name ?: info?.name, changed)
            if (info?.sha256 == null) ensureMovieSha(uri)
        }
    }

    fun selectPickedMovie(uri: Uri) {
        val key = uri.toString()
        releasePersistableGrant(SettingsStore.movieUri?.takeIf { it != key })
        val token = pickerProbeTokens.next(key)
        val oldName = SettingsStore.movieName.takeUnless { shouldClearMovieName(SettingsStore.movieUri, key) }
        MovieSelectionStore.select(uri, oldName)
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
                val file = inspect(uri)
                if (!isCurrentPicker(uri, generation, token)) return@launch
                if (file == null) {
                    forgetUnavailableMovie()
                    return@launch
                }

                val previous = libraryMovie(key)
                var changed = false
                val resolver = MovieSelectionResolver(
                    probeMetadata = { value, name ->
                        val metadata = MediaProbe.probe(appContext, value, name)
                        changed = movieContentChanged(metadata, previous, file)
                        mergeCachedInfo(metadata, previous, file)
                    },
                    probeSha256 = {
                        if (shaProbes.isActive(key)) null else readSha(it)
                    },
                )
                val info = resolver.resolve(uri, oldName) { metadata ->
                    if (!isCurrentPicker(uri, generation, token)) return@resolve false
                    if (changed) shaProbes.invalidate(key)
                    publish(uri, metadata, metadata?.name ?: oldName, changed)
                    true
                }
                if (!isCurrentPicker(uri, generation, token)) return@launch

                val finalInfo = if (changed) info else mergeCachedInfo(info, libraryMovie(key), file)
                publish(uri, finalInfo, finalInfo?.name ?: oldName, changed && finalInfo?.sha256 == null)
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

    private fun libraryMovie(key: String): LibraryMovie? = MediaLibraryStore.movies.value.firstOrNull { it.uri == key }

    private fun isCurrent(uri: Uri, generation: Long): Boolean = MovieSelectionStore.generation.value == generation &&
        MovieSelectionStore.uri.value == uri &&
        SettingsStore.movieUri == uri.toString()

    private fun isCurrentPicker(uri: Uri, generation: Long, token: Long): Boolean {
        val samePicker = pickerProbeTokens.isCurrent(uri.toString(), token)
        return samePicker && isCurrent(uri, generation)
    }

    private fun publish(uri: Uri, info: MediaInfo?, name: String?, changed: Boolean = false) {
        if (name != null) SettingsStore.movieName = name
        MovieSelectionStore.update(name = name, info = if (changed) info ?: MediaInfo() else info)
        MediaLibraryStore.upsertInfo(uri, name, info, discardCachedHash = changed)
    }

    private fun forgetUnavailableMovie() {
        releasePersistableGrant(SettingsStore.movieUri)
        SettingsStore.movieUri = null
        SettingsStore.movieName = null
        MovieSelectionStore.clear()
        MovieSelectionStore.setAccessLost()
    }

    fun releaseGrantUnlessSelected(uri: String) {
        releasePersistableGrant(SettingsStore.movieUri?.takeIf { it != uri })
    }

    private fun releasePersistableGrant(uri: String?) {
        releasePersistableUriGrant(uri) { target, flags ->
            appContext.contentResolver.releasePersistableUriPermission(target, flags)
        }
    }

    private suspend fun inspect(uri: Uri): MovieFileState? = withContext(Dispatchers.IO) {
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
            MovieFileState(size, modifiedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
}

internal data class MovieFileState(val size: Long?, val modifiedAt: Long?)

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
