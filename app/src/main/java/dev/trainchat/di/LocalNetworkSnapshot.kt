package dev.trainchat.di

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/** Read-only view of local network availability used by the home hint. */
data class LocalNetworkSnapshot(
    val hasLocalNetwork: Boolean,
    val wifi: Boolean,
)

@Suppress("DEPRECATION")
fun readLocalNetwork(context: Context): LocalNetworkSnapshot {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return LocalNetworkSnapshot(false, false)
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
    return LocalNetworkSnapshot(local, wifi)
}

/** Registers an observer for local Wi-Fi and Ethernet and returns its unregister action. */
fun observeLocalNetwork(
    context: Context,
    onChange: () -> Unit,
): () -> Unit {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onChange()
        override fun onLost(network: Network) = onChange()
        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) = onChange()
    }
    try {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .build()
        manager?.registerNetworkCallback(request, callback)
    } catch (_: Exception) {
        // мониторинг сети недоступен — подсказка останется статичной
    }
    return {
        try {
            manager?.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
            // callback уже снят
        }
    }
}
