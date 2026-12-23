package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.util.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

object ThumbnailLoader {

    private val cache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** Bumped on invalidation so Compose keys and in-flight loads see a new generation. */
    private val _generation = MutableStateFlow(0L)
    val generation: StateFlow<Long> = _generation.asStateFlow()

    private fun key(uri: Uri, contentRevision: String?, generation: Long): String = buildString {
        append(uri.toString())
        append('#')
        append(generation)
        if (!contentRevision.isNullOrBlank()) {
            append('#')
            append(contentRevision)
        }
    }

    fun cached(uri: Uri, contentRevision: String? = null): Bitmap? = cache.get(key(uri, contentRevision, _generation.value))

    suspend fun load(
        context: Context,
        uri: Uri,
        contentRevision: String? = null,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val generation = _generation.value
        val cacheKey = key(uri, contentRevision, generation)
        cache.get(cacheKey)?.let { return@withContext it }
        val bitmap = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(480, 270), null)
        }.getOrNull()
        // A concurrent invalidation may have replaced the generation while the
        // provider decoded: never publish that stale bitmap under the new key.
        if (bitmap != null && generation == _generation.value) cache.put(cacheKey, bitmap)
        bitmap
    }

    /** Drops every preview for [uri] when its content revision or fingerprint changes. */
    fun invalidate(uri: Uri) {
        val prefix = uri.toString() + "#"
        val exact = uri.toString()
        cache.snapshot().keys
            .filter { it == exact || it.startsWith(prefix) }
            .forEach(cache::remove)
        _generation.value += 1
    }
}
