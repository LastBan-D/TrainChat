@file:Suppress("FunctionNaming")

package dev.trainchat.ui.join

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus

/** Предупреждение о смене комнаты при живом подключении. */
@Composable
internal fun JoinHistoryWarning() {
    Text(
        text = stringResource(R.string.join_history_warning),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Карточка успешного подключения с переходом в плеер и чат. */
@Composable
internal fun JoinConnectedCard(
    peerName: String?,
    onOpenWatch: () -> Unit,
    onOpenChat: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.common_connected),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = peerName ?: stringResource(R.string.common_peer),
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onOpenWatch) { Text(stringResource(R.string.common_watch)) }
                OutlinedButton(onClick = onOpenChat) { Text(stringResource(R.string.common_chat)) }
            }
        }
    }
}

/** Пояснение, в какой сети работает комната из последнего QR. */
@Composable
internal fun JoinNetworkLabel(hasWifi: Boolean) {
    Text(
        text = if (hasWifi) {
            stringResource(R.string.join_hotspot_room)
        } else {
            stringResource(R.string.join_shared_wifi)
        },
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Тексты состояния «ищем/подключаемся», пока связи нет. */
@Composable
internal fun JoinConnecting(status: ConnectionStatus) {
    Text(
        text = when (status) {
            ConnectionStatus.Reconnecting -> stringResource(R.string.join_reconnecting)
            else -> stringResource(R.string.join_searching)
        },
        style = MaterialTheme.typography.titleMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        text = stringResource(R.string.join_wifi_prompt),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Ошибка подключения: настройки при нехватке разрешений и повтор. */
@Composable
internal fun JoinErrorCard(
    message: String,
    needsPermission: Boolean,
    retryEnabled: Boolean,
    onOpenSettings: () -> Unit,
    onRetry: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (needsPermission) {
                    Button(
                        onClick = onOpenSettings,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.common_settings))
                    }
                }
                TextButton(
                    onClick = onRetry,
                    enabled = retryEnabled,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.common_retry))
                }
            }
        }
    }
}
