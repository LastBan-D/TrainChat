package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object ThumbnailLoader {

    private val cache = object : LruCache<String, Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun cached(uri: Uri): Bitmap? = cache.get(uri.toString())

    suspend fun load(context: Context, uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        cache.get(uri.toString())?.let { return@withContext it }
        val bitmap = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(480, 270), null)
        }.getOrNull()
        if (bitmap != null) cache.put(uri.toString(), bitmap)
        bitmap
    }
}
