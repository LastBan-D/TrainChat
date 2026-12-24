@file:Suppress("FunctionNaming")

package dev.trainchat.ui.join

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.ui.qr.QrScanner

/** Подсказка и сканер QR; разбор кадра остаётся за экраном входа. */
@Composable
internal fun JoinQrSection(
    scannerKey: Int,
    onDecoded: (PairingPayload) -> Unit,
    onError: (String?) -> Unit,
    // Отдельный канал: ошибка камеры не должна remount'ить сканер (цикл при отсутствующей камере).
    onCameraError: (String?) -> Unit = onError,
) {
    Text(
        text = stringResource(R.string.join_scan_hint),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .height(340.dp),
        shape = RoundedCornerShape(24.dp),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            key(scannerKey) {
                QrScanner(
                    onResult = { text -> decodePairingQr(text, onDecoded, onError) },
                    onError = onCameraError,
                )
            }
        }
    }
}

/**
 * Разбор QR-кадра без показа технических деталей исключения: UI сам
 * подставляет локализованный текст по null-ошибке.
 */
internal fun decodePairingQr(
    text: String,
    onDecoded: (PairingPayload) -> Unit,
    onError: (String?) -> Unit,
) {
    runCatching { PairingPayload.decode(text) }
        .onSuccess(onDecoded)
        .onFailure { error ->
            // Never log the raw decoder message: malformed address fields echo
            // arbitrary host-name/password fragments into the diagnostic ring.
            DiagnosticsLog.add("QR: не удалось разобрать код (${error::class.simpleName})")
            onError(null)
        }
}

/** Ошибка кадра: неверный QR или отказ камеры. */
@Composable
internal fun JoinScanError(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}
