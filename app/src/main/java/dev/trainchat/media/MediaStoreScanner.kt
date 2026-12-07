package dev.trainchat.media

import android.content.ContentUris
import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Сканирование видео через MediaStore. Не копирует файлы и не читает содержимое. */
object MediaStoreScanner {

    suspend fun scan(context: Context, limit: Int = 200): List<LibraryMovie> =
        withContext(Dispatchers.IO) {
            val collections = listOf(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                MediaStore.Video.Media.INTERNAL_CONTENT_URI,
            )
            val found = mutableListOf<LibraryMovie>()
            val projection = arrayOf(
                MediaStore.Video.Media._ID,
                MediaStore.Video.Media.DISPLAY_NAME,
                MediaStore.Video.Media.DURATION,
                MediaStore.Video.Media.SIZE,
                MediaStore.Video.Media.DATE_ADDED,
            )

            for (collection in collections) {
                runCatching {
                    context.contentResolver.query(
                        collection,
                        projection,
                        null,
                        null,
                        "${MediaStore.Video.Media.DATE_ADDED} DESC",
                    )?.use { cursor ->
                        val idIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                        val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                        val durationIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                        val sizeIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                        val addedIndex = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)

                        while (cursor.moveToNext() && found.size < limit) {
                            val id = cursor.getLong(idIndex)
                            val name = cursor.getString(nameIndex) ?: "Видео"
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
                }
            }
            found
        }
}
