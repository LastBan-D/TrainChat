@file:Suppress("FunctionNaming")

package dev.trainchat.ui.create

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.ui.qr.QrCode
import dev.trainchat.ui.util.copySensitiveClipboard

/**
 * Карточка комнаты: QR, отпечаток ключа, SSID и адреса.
 * Код содержит PSK, поэтому копирование идёт в чувствительный клипборд.
 */
@Composable
internal fun CreateRoomQrCard(
    payload: PairingPayload,
    addresses: List<String>,
    showCode: Boolean,
    onShowCodeChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.create_qr_caption),
                style = MaterialTheme.typography.titleMedium,
            )
            QrCode(content = payload.encode(), modifier = Modifier.size(240.dp))
            Text(
                text = stringResource(R.string.create_key_label, payload.fingerprint()),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            payload.wifiSsid?.let {
                Text(
                    text = stringResource(R.string.create_wifi_label, it),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // Адрес имеет смысл только в общей сети. В режиме точки доступа
            // гость идёт через её шлюз, а wlan0 — это интерфейс роутера.
            if (addresses.isNotEmpty() && payload.hostAddress != null) {
                Text(
                    text = addresses.joinToString(", "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            TextButton(
                onClick = {
                    // Код содержит PSK: sensitive-клип + автоочистка.
                    copySensitiveClipboard(context, payload.encode())
                },
            ) {
                Text(stringResource(R.string.create_copy_code))
            }
            Text(
                text = stringResource(R.string.create_code_warning),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = { onShowCodeChange(!showCode) }) {
                Text(
                    if (showCode) {
                        stringResource(R.string.create_hide_code)
                    } else {
                        stringResource(R.string.create_show_code)
                    },
                )
            }
            if (showCode) {
                Text(
                    text = stringResource(R.string.create_manual_code_hint),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = payload.encode(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
