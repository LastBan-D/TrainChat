package dev.trainchat.ui.qr

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.WriterException
import com.google.zxing.qrcode.QRCodeWriter
import dev.trainchat.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * QR-код с данными спаривания.
 *
 * Кодирование ZXing и заполнение 720×720 пикселей — заметная работа: на
 * Main-потоке она даёт jank при открытии экрана комнаты. Поэтому генерация
 * идёт в [Dispatchers.Default], пока показывается индикатор.
 */
@Composable
fun QrCode(
    content: String,
    modifier: Modifier = Modifier,
    sizePx: Int = 720,
) {
    val result by key(content, sizePx) {
        produceState<Result<Bitmap>?>(initialValue = null) {
            value = withContext(Dispatchers.Default) {
                try {
                    Result.success(generate(content, sizePx))
                } catch (error: WriterException) {
                    Result.failure(error)
                } catch (error: IllegalArgumentException) {
                    Result.failure(error)
                }
            }
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val ready = result?.getOrNull()
        when {
            ready != null -> Image(
                bitmap = ready.asImageBitmap(),
                contentDescription = stringResource(R.string.lib_qr_description),
                modifier = Modifier.matchParentSize(),
            )

            result == null -> CircularProgressIndicator(Modifier.size(32.dp))
            else -> Text(
                text = stringResource(R.string.create_qr_failed),
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

private fun generate(content: String, sizePx: Int): Bitmap {
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
    val pixels = IntArray(sizePx * sizePx)
    for (y in 0 until sizePx) {
        for (x in 0 until sizePx) {
            pixels[y * sizePx + x] = if (matrix[x, y]) {
                0xFF000000.toInt()
            } else {
                0xFFFFFFFF.toInt()
            }
        }
    }
    return createBitmap(sizePx, sizePx).apply {
        setPixels(pixels, 0, sizePx, 0, 0, sizePx, sizePx)
    }
}
