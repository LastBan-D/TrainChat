package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import android.util.Base64
import java.io.ByteArrayOutputStream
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

    fun toBase64Jpeg(
        context: Context,
        uri: Uri,
        maxSide: Int = 1600,
        maxBytes: Int = 180_000,
    ): String? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (_: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // Защита от «бомбы»: огромные картинки не декодируем даже с
        // inSampleSize — это OOM задолго до сжатия.
        if (bounds.outWidth > MAX_SOURCE_SIDE || bounds.outHeight > MAX_SOURCE_SIDE) return null
        if (bounds.outWidth.toLong() * bounds.outHeight > MAX_SOURCE_PIXELS) return null

        val sample = sampleSize(bounds.outWidth, bounds.outHeight, maxSide)
        val decoded = runCatching {
            resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(
                    it,
                    null,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                )
            }
        }.getOrNull() ?: return null

        val oriented = runCatching { applyOrientation(context, uri, decoded) }
            .getOrDefault(decoded)

        val scale = min(1f, maxSide.toFloat() / maxOf(oriented.width, oriented.height, 1))
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                oriented,
                (oriented.width * scale).toInt().coerceAtLeast(1),
                (oriented.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            oriented
        }

        try {
            var quality = 85
            while (quality >= 35) {
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                val bytes = out.toByteArray()
                if (bytes.size <= maxBytes) {
                    return Base64.encodeToString(bytes, Base64.NO_WRAP)
                }
                quality -= 10
            }
            return null
        } finally {
            if (scaled !== oriented) scaled.recycle()
            if (oriented !== decoded) oriented.recycle()
            decoded.recycle()
        }
    }

    private fun sampleSize(width: Int, height: Int, maxSide: Int): Int {
        var sample = 1
        val target = maxSide.coerceAtLeast(1) * 2
        while (width / sample > target || height / sample > target) {
            sample *= 2
        }
        return sample
    }

    private fun applyOrientation(context: Context, uri: Uri, source: Bitmap): Bitmap {
        val exif = runCatching {
            context.contentResolver.openInputStream(uri)?.use { ExifInterface(it) }
        }.getOrNull() ?: return source

        val orientation = exif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return source
        }
        return runCatching {
            Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        }.getOrDefault(source)
    }
}
