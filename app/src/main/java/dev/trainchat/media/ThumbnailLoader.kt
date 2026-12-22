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

    private fun key(uri: Uri, contentRevision: String?): String = if (contentRevision.isNullOrBlank()) {
        uri.toString()
    } else {
        uri.toString() + "#" + contentRevision
    }

    fun cached(uri: Uri, contentRevision: String? = null): Bitmap? = cache.get(key(uri, contentRevision))

    suspend fun load(
        context: Context,
        uri: Uri,
        contentRevision: String? = null,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val cacheKey = key(uri, contentRevision)
        cache.get(cacheKey)?.let { return@withContext it }
        val bitmap = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(480, 270), null)
        }.getOrNull()
        if (bitmap != null) cache.put(cacheKey, bitmap)
        bitmap
    }

    /** Drops every preview for [uri] when its content revision or fingerprint changes. */
    fun invalidate(uri: Uri) {
        val prefix = uri.toString() + "#"
        val exact = uri.toString()
        cache.snapshot().keys
            .filter { it == exact || it.startsWith(prefix) }
            .forEach(cache::remove)
    }
}
