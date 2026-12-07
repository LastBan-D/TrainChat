package dev.trainchat.ui.components

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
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

private data class LocalNetworkState(
    val hasLocalNetwork: Boolean,
    val wifi: Boolean,
)

/**
 * Read-only подсказка о локальной сети. Не меняет транспорт и не считает
 * отсутствие интернета ошибкой: приложению нужен только локальный сегмент.
 */
@Composable
fun LocalNetworkHint(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var state by remember { mutableStateOf(readNetwork(context)) }

    DisposableEffect(context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                state = readNetwork(context)
            }

            override fun onLost(network: Network) {
                state = readNetwork(context)
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities,
            ) {
                state = readNetwork(context)
            }
        }
        try {
            manager?.registerDefaultNetworkCallback(callback)
        } catch (_: Exception) {
            // мониторинг сети недоступен — подсказка останется статичной
        }
        onDispose {
            try {
                manager?.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
                // callback уже снят
            }
        }
    }

    val text = when {
        state.hasLocalNetwork && state.wifi -> "Локальная Wi-Fi-сеть · интернет не нужен"
        state.hasLocalNetwork -> "Локальная сеть доступна · интернет не нужен"
        else -> "Нет локальной сети — подключитесь к Wi-Fi"
    }
    Text(
        text = text,
        modifier = modifier,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Suppress("DEPRECATION")
private fun readNetwork(context: Context): LocalNetworkState {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return LocalNetworkState(false, false)
    var local = false
    var wifi = false
    manager.allNetworks.forEach { network ->
        val capabilities = manager.getNetworkCapabilities(network) ?: return@forEach
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            wifi = true
            local = true
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            local = true
        }
    }
    return LocalNetworkState(local, wifi)
}
