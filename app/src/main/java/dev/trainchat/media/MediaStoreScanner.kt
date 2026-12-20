package dev.trainchat.media

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Сканирование видео через MediaStore. Не копирует файлы и не читает содержимое. */
object MediaStoreScanner {

    internal suspend fun refreshLibrary(context: Context, hasFullAccess: () -> Boolean): Boolean {
        MediaLibraryStore.loaded.first { it }
        val result = scanResult(context)
        val found = result.movies
        // Удаляем только MediaStore-записи после полного успешного обхода
        // обоих каталогов. Ошибка/отсутствие курсора и SAF-гранты не означают,
        // что сохранённая запись исчезла.
        val stale = if (hasFullAccess()) {
            staleMediaStoreUris(
                MediaLibraryStore.movies.value.map { it.uri },
                found.map { it.uri },
                result.complete,
            ).toSet()
        } else {
            emptySet()
        }
        MediaLibraryStore.reconcileScan(found, stale)
        return found.isNotEmpty()
    }

    internal fun staleMediaStoreUris(
        existing: List<String>,
        found: List<String>,
        scanComplete: Boolean = true,
    ): List<String> {
        if (!scanComplete) return emptyList()
        val foundSet = found.toSet()
        return existing.filter { it.startsWith("content://media/") && it !in foundSet }
    }

    suspend fun scan(
        context: Context,
        limit: Int = 200,
    ): List<LibraryMovie> = scanResult(context, limit).movies

    private data class ScanResult(val movies: List<LibraryMovie>, val complete: Boolean)

    private suspend fun scanResult(context: Context, limit: Int = 200): ScanResult = withContext(Dispatchers.IO) {
        val collections = listOf(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            MediaStore.Video.Media.INTERNAL_CONTENT_URI,
        )
        val found = mutableListOf<LibraryMovie>()
        var complete = true
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DATE_ADDED,
        )

        for (collection in collections) {
            try {
                val cursor = context.contentResolver.query(
                    collection,
                    projection,
                    null,
                    null,
                    "${MediaStore.Video.Media.DATE_ADDED} DESC",
                )
                if (cursor == null) {
                    complete = false
                    continue
                }
                cursor.use {
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val durationIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val addedIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)

                    while (cursor.moveToNext() && found.size < limit) {
                        val id = cursor.getLong(idIndex)
                        val name = resolveMovieName(context, cursor.getString(nameIndex))
                        val uri = ContentUris.withAppendedId(collection, id)
                        found += LibraryMovie(
                            uri = uri.toString(),
                            name = name,
                            durationMs = cursor.getLong(durationIndex).takeIf { it > 0 },
                            sizeBytes = cursor.getLong(sizeIndex).takeIf { it > 0 },
                            addedAt = cursor.getLong(addedIndex) * 1_000L,
                        )
                    }
                }
            } catch (_: Exception) {
                complete = false
            }
        }
        // A bounded result cannot prove that omitted entries disappeared.
        if (found.size >= limit) complete = false
        ScanResult(found, complete)
    }

    internal fun resolveMovieName(context: Context, name: String?): String = name?.takeIf(String::isNotBlank)
        ?: context.getString(dev.trainchat.R.string.common_video_name)
}
