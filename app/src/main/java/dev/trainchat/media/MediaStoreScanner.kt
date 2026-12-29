package dev.trainchat.media

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Сканирование видео через MediaStore. Не копирует файлы и не читает содержимое. */
object MediaStoreScanner {

    internal enum class RefreshResult { FOUND, EMPTY, FAILED }

    internal suspend fun refreshLibrary(context: Context, hasFullAccess: () -> Boolean): RefreshResult {
        if (!mediaLibraryStore.awaitReady()) return RefreshResult.FAILED
        val hadFullAccess = hasFullAccess()
        val existing = mediaLibraryStore.movies.value.map { it.uri }
        val result = scanResult(context, tracked = if (hadFullAccess) existing.toSet() else emptySet())
        // Applying a failed scan can evict stored entries at the library size limit.
        if (result.queryFailed) return RefreshResult.FAILED
        val found = result.movies
        // Удаляем только MediaStore-записи после полного успешного обхода
        // обоих каталогов. Ошибка/отсутствие курсора и SAF-гранты не означают,
        // что сохранённая запись исчезла.
        val stale = if (hadFullAccess && hasFullAccess()) {
            staleMediaStoreUris(
                existing,
                found.map { it.uri },
                result.complete,
            ).toSet()
        } else {
            emptySet()
        }
        withContext(Dispatchers.IO) { mediaLibraryStore.reconcileScan(found, stale) }
        mediaLibraryStore.refreshAccessState()
        return if (found.isNotEmpty()) RefreshResult.FOUND else RefreshResult.EMPTY
    }

    internal fun staleMediaStoreUris(
        existing: List<String>,
        found: List<String>,
        scanComplete: Boolean = true,
    ): List<String> {
        if (!scanComplete) return emptyList()
        val foundSet = found.toSet()
        return existing.filter { uri ->
            // The picker and SAF can also use the media authority, but aren't rows of either queried collection.
            val collection = uri.substringBeforeLast('/')
            (collection == "content://media/external/video/media" || collection == "content://media/internal/video/media") &&
                uri.substringAfterLast('/').toLongOrNull() != null &&
                uri !in foundSet
        }
    }

    suspend fun scan(
        context: Context,
        limit: Int = 200,
    ): List<LibraryMovie> = scanResult(context, limit).movies

    private data class ScanResult(val movies: List<LibraryMovie>, val complete: Boolean, val queryFailed: Boolean)

    private suspend fun scanResult(
        context: Context,
        limit: Int = 200,
        tracked: Set<String> = emptySet(),
    ): ScanResult = withContext(Dispatchers.IO) {
        val collections = listOf(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.INTERNAL_CONTENT_URI,
        )
        val found = mutableListOf<LibraryMovie>()
        var queryFailed = false
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.DATE_MODIFIED,
            MediaStore.Video.Media.GENERATION_MODIFIED,
        )

        for (collection in collections) {
            var collected = 0
            try {
                val cursor = context.contentResolver.query(
                    collection,
                    projection,
                    null,
                    null,
                    "${MediaStore.Video.Media.DATE_ADDED} DESC",
                )
                if (cursor == null) {
                    queryFailed = true
                    continue
                }
                cursor.use {
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val durationIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val addedIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                    val modifiedIndex = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                    val generationIndex = cursor.getColumnIndex(MediaStore.Video.Media.GENERATION_MODIFIED)

                    // Stream the remaining cursor windows only to reconcile existing library items.
                    while ((collected < limit || tracked.isNotEmpty()) && cursor.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        val id = cursor.getLong(idIndex)
                        val uri = ContentUris.withAppendedId(collection, id)
                        if (collected >= limit && uri.toString() !in tracked) continue
                        collected++
                        val displayName = cursor.getString(nameIndex)
                        val name = resolveMovieName(context, displayName)
                        val size = cursor.getLong(sizeIndex).takeIf { it > 0 }
                        val modified = if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) {
                            cursor.getLong(modifiedIndex).takeIf { it > 0 }
                        } else {
                            null
                        }
                        val generation = if (generationIndex >= 0 && !cursor.isNull(generationIndex)) {
                            cursor.getLong(generationIndex).takeIf { it > 0 }
                        } else {
                            null
                        }
                        val revision = mediaStoreRevision(modified, generation, size)
                        found += LibraryMovie(
                            uri = uri.toString(),
                            name = name,
                            fallbackName = displayName.isNullOrBlank(),
                            durationMs = cursor.getLong(durationIndex).takeIf { it > 0 },
                            sizeBytes = size,
                            addedAt = cursor.getLong(addedIndex) * 1_000L,
                            contentRevision = revision,
                        )
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                queryFailed = true
            }
        }
        val complete = !queryFailed && (tracked.isNotEmpty() || found.size < limit)
        val newest = found.sortedByDescending { it.addedAt }
        val selected = newest.take(limit)
        val selectedUris = selected.mapTo(mutableSetOf()) { it.uri }
        val retained = newest.filter { it.uri in tracked && it.uri !in selectedUris }
        ScanResult(selected + retained, complete = complete, queryFailed = queryFailed)
    }

    internal fun resolveMovieName(context: Context, name: String?): String = name?.takeIf(String::isNotBlank)
        ?: context.getString(dev.trainchat.R.string.common_video_name)
}

internal fun mediaStoreRevision(modified: Long?, generation: Long?, size: Long?): String? {
    if (modified == null && generation == null) return null
    return "d:$modified|g:$generation|s:$size"
}
