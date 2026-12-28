package dev.trainchat.ui.components

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.trainchat.R
import dev.trainchat.di.observeLocalNetwork
import dev.trainchat.di.readLocalNetwork

/**
 * Read-only подсказка о локальной сети. Не меняет транспорт и не считает
 * отсутствие интернета ошибкой: приложению нужен только локальный сегмент.
 */
@Composable
fun LocalNetworkHint(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(readLocalNetwork(context)) }

    DisposableEffect(context) {
        val dispose = observeLocalNetwork(context) { state = readLocalNetwork(context) }
        onDispose(dispose)
    }

    val text = when {
        state.hasLocalNetwork && state.wifi -> stringResource(R.string.hint_wifi_local)
        state.hasLocalNetwork -> stringResource(R.string.hint_local_available)
        else -> stringResource(R.string.hint_no_local_network)
    }
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
