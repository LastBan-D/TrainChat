package dev.trainchat.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.min

/**
 * Сжатие фото перед отправкой: длинная сторона ≤ 1600 px, JPEG, ≤ 180 КБ.
 * Этого достаточно для экрана телефона и мгновенной передачи по Wi-Fi.
 */
object ImageCompressor {

    fun toBase64Jpeg(
        context: Context,
        uri: Uri,
        maxSide: Int = 1600,
        maxBytes: Int = 180_000,
    ): String? {
        val original = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it)
        } ?: return null

        val scale = min(1f, maxSide.toFloat() / maxOf(original.width, original.height, 1))
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(
                original,
                (original.width * scale).toInt().coerceAtLeast(1),
                (original.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            original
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
            if (scaled !== original) scaled.recycle()
            original.recycle()
        }
    }
}
