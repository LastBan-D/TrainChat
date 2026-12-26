package dev.trainchat.media

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import dev.trainchat.proto.MediaInfo
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Дешёвая идентичность фильма для предупреждения «файлы не совпадают».
 *
 * По умолчанию SHA-256 не считается: для гигабайтного файла это долго.
 * Хеш добавляется только при явном `computeSha256 = true`; размера,
 * длительности и имени достаточно, чтобы поймать большинство ошибок выбора.
 */
object MediaProbe {

    suspend fun probe(
        context: Context,
        uri: Uri,
        displayName: String?,
        computeSha256: Boolean = false,
    ): MediaInfo? = withContext(Dispatchers.IO) {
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
            MediaInfo(
                name = name,
                sizeBytes = size,
                durationMs = duration,
                sha256 = if (computeSha256) sha256Blocking(context, uri) else null,
            )
        }
    }

    /**
     * Только SHA-256 файла — отдельно от метаданных, чтобы имя и размер можно
     * было показать сразу, не дожидаясь полного чтения большого/облачного файла.
     */
    suspend fun sha256(context: Context, uri: Uri): String? = withContext(Dispatchers.IO) { sha256Blocking(context, uri) }

    private suspend fun sha256Blocking(context: Context, uri: Uri): String? = try {
        currentCoroutineContext().ensureActive()
        val digest = MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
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
