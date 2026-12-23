package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.annotation.VisibleForTesting
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

object ThumbnailLoader {

    private const val CACHE_BUDGET_BYTES = 4 * 1024 * 1024
    private const val KEY_SEPARATOR = '\u0000'

    private val cache = object : LruCache<String, Bitmap>(CACHE_BUDGET_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private val lock = Any()

    /**
     * Per-URI invalidation counters. Compose observes only the flow of its own
     * URI, so replacing one file never restarts thumbnail loads for every row.
     */
    private val versions = ConcurrentHashMap<String, MutableStateFlow<Long>>()

    @VisibleForTesting
    internal var decode: suspend (Context, Uri) -> Bitmap? = { context, uri -> decodeThumbnail(context, uri) }

    private suspend fun decodeThumbnail(context: Context, uri: Uri): Bitmap? = runCatching {
        context.contentResolver.loadThumbnail(uri, Size(480, 270), null)
    }.getOrNull()

    private fun versionFlow(uriKey: String): MutableStateFlow<Long> = versions.computeIfAbsent(uriKey) { MutableStateFlow(0L) }

    private fun currentVersion(uriKey: String): Long = versions[uriKey]?.value ?: 0L

    /** Version of [uri]; changes only when that URI is invalidated. */
    fun version(uri: Uri): StateFlow<Long> = versionFlow(uri.toString()).asStateFlow()

    private fun key(uriKey: String, contentRevision: String?, version: Long): String = buildString {
        append(uriKey)
        append(KEY_SEPARATOR)
        append(version)
        append(KEY_SEPARATOR)
        append(contentRevision.orEmpty())
    }

    private fun prefix(uriKey: String): String = "$uriKey$KEY_SEPARATOR"

    fun cached(uri: Uri, contentRevision: String? = null): Bitmap? {
        val uriKey = uri.toString()
        return cache.get(key(uriKey, contentRevision, currentVersion(uriKey)))
    }

    suspend fun load(
        context: Context,
        uri: Uri,
        contentRevision: String? = null,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val uriKey = uri.toString()
        val version = versionFlow(uriKey).value
        val cacheKey = key(uriKey, contentRevision, version)
        cache.get(cacheKey)?.let { return@withContext it }
        val bitmap = decode(context, uri)
        if (bitmap != null) {
            synchronized(lock) {
                // A concurrent invalidation may have bumped the per-URI version
                // while the provider decoded: never publish that stale bitmap.
                if (versionFlow(uriKey).value == version) {
                    cache.put(cacheKey, bitmap)
                }
            }
        }
        bitmap
    }

    /** Drops every preview for [uri] when its content or access state changes. */
    fun invalidate(uri: Uri) {
        val uriKey = uri.toString()
        synchronized(lock) {
            val flow = versionFlow(uriKey)
            flow.value += 1
            val prefix = prefix(uriKey)
            cache.snapshot().keys
                .filter { it.startsWith(prefix) || it == uriKey }
                .forEach(cache::remove)
        }
    }

    @VisibleForTesting
    internal fun cacheSizeBytesForTests(): Int = cache.size()

    @VisibleForTesting
    internal fun resetForTests() {
        synchronized(lock) {
            cache.evictAll()
            versions.clear()
        }
        decode = { context, uri -> decodeThumbnail(context, uri) }
    }
}
