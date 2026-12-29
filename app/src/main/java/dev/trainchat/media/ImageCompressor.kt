package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.util.Base64
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.min

/**
 * Сжатие фото перед отправкой: длинная сторона ≤ 1600 px, JPEG, ≤ 180 КБ.
 *
 * Декодирование идёт с `inSampleSize`, а не в полном разрешении: иначе фото
 * с камеры 100 МП съедает сотни мегабайт ещё до сжатия.
 */
object ImageCompressor {

    /** 80 МП и 20 000 px по стороне — с большим запасом к реальным камерам. */
    private const val MAX_SOURCE_PIXELS = 80_000_000L
    private const val MAX_SOURCE_SIDE = 20_000
    private const val MAX_SOURCE_BYTES = 128L * 1024 * 1024

    fun toBase64Jpeg(
        context: Context,
        uri: Uri,
        maxSide: Int = 1600,
        maxBytes: Int = 180_000,
    ): String? {
        val snapshot = runCatching { File.createTempFile("photo-", ".input", context.cacheDir) }.getOrNull()
            ?: return null
        try {
            if (!copySource(context, uri, snapshot)) return null
            val decoded = decodeSampled(snapshot, maxSide) ?: return null
            return compress(snapshot, decoded, maxSide, maxBytes)
        } finally {
            snapshot.delete()
        }
    }

    @Suppress("NestedBlockDepth")
    private fun copySource(context: Context, uri: Uri, snapshot: File): Boolean = try {
        context.contentResolver.openInputStream(uri)?.use { source ->
            snapshot.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_SOURCE_BYTES) return false
                    output.write(buffer, 0, count)
                }
            }
        } != null
    } catch (_: Exception) {
        false
    }

    private fun decodeSampled(snapshot: File, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsResult = runCatching { BitmapFactory.decodeFile(snapshot.path, bounds) }
        if (boundsResult.isFailure) return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        if (bounds.outWidth > MAX_SOURCE_SIDE || bounds.outHeight > MAX_SOURCE_SIDE) return null
        if (bounds.outWidth.toLong() * bounds.outHeight > MAX_SOURCE_PIXELS) return null

        val sample = sampleSize(bounds.outWidth, bounds.outHeight, maxSide)
        return runCatching {
            BitmapFactory.decodeFile(snapshot.path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    private fun compress(snapshot: File, decoded: Bitmap, maxSide: Int, maxBytes: Int): String? {
        var oriented = decoded
        var scaled = decoded
        try {
            oriented = applyOrientation(snapshot, decoded)
            val scale = min(1f, maxSide.toFloat() / maxOf(oriented.width, oriented.height, 1))
            scaled = if (scale < 1f) {
                oriented.scale(
                    (oriented.width * scale).toInt().coerceAtLeast(1),
                    (oriented.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                oriented
            }
            while (true) {
                encodeWithinBudget(scaled, maxBytes)?.let { return it }
                if (scaled.width == 1 && scaled.height == 1) return null
                val smaller = scaled.scale(
                    (scaled.width / 2).coerceAtLeast(1),
                    (scaled.height / 2).coerceAtLeast(1),
                    true,
                )
                if (scaled !== oriented) scaled.recycle()
                scaled = smaller
            }
        } finally {
            if (scaled !== oriented) scaled.recycle()
            if (oriented !== decoded) oriented.recycle()
            decoded.recycle()
        }
    }

    private fun encodeWithinBudget(bitmap: Bitmap, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        for (quality in 85 downTo 35 step 10) {
            out.reset()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= maxBytes) {
                return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
            }
        }
        return null
    }

    private fun sampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        val target = maxSide.coerceAtLeast(1) * 2
        while (width / sample > target || height / sample > target) {
            sample *= 2
        }
        return sample
    }

    private fun applyOrientation(snapshot: File, source: Bitmap): Bitmap {
        val exif = runCatching {
            ExifInterface(snapshot)
        }.getOrNull() ?: return source

        val orientation = exif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_TRANSPOSE, ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(if (orientation == ExifInterface.ORIENTATION_TRANSPOSE) 90f else -90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return source
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }
}
