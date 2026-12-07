package dev.trainchat.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Дешёвая идентичность фильма для предупреждения «файлы не совпадают».
 *
 * SHA-256 здесь сознательно не считается: для гигабайтного файла это долго
 * и должно выполняться отдельным явным действием. Размера и длительности
 * достаточно, чтобы поймать большинство ошибок выбора.
 */
object MediaProbe {

    suspend fun probe(context: Context, uri: Uri, displayName: String?): MediaInfo? =
        withContext(Dispatchers.IO) {
            val resolver = context.contentResolver
            val name = displayName ?: queryName(context, uri)
            val size = runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (index >= 0 && !cursor.isNull(index)) cursor.getLong(index) else null
                    } else {
                        null
                    }
                }
            }.getOrNull()

            val duration = runCatching {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(context, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()
                }
            }.getOrNull()

            if (name == null && size == null && duration == null) {
                null
            } else {
                MediaInfo(name = name, sizeBytes = size, durationMs = duration)
            }
        }

    private fun queryName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
    }.getOrNull()
}
