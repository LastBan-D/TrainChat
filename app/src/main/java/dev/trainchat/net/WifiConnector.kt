package dev.trainchat.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Гость: подключается к точке доступа хоста.
 *
 * `WifiNetworkSpecifier` — штатный способ Android 10+ подключиться к сети
 * без ручных действий пользователя и без доступа к списку сохранённых сетей.
 */
class WifiConnector(private val context: Context) {

    private val connectivityManager: ConnectivityManager? =
        context.getSystemService(ConnectivityManager::class.java)

    private var callback: ConnectivityManager.NetworkCallback? = null
    private var connectedNetwork: Network? = null

    suspend fun connect(ssid: String, passphrase: String): Network {
        val manager = connectivityManager ?: error("Нет доступа к сетевому стеку")

        return suspendCancellableCoroutine { continuation ->
            val specifier = WifiNetworkSpecifier.Builder()
                .setSsid(ssid)
                .setWpa2Passphrase(passphrase)
                .build()

            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .setNetworkSpecifier(specifier)
                .build()

            val networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    connectedNetwork = network
                    if (continuation.isActive) continuation.resume(network)
                }

                override fun onUnavailable() {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException("Не удалось подключиться к точке доступа"),
                        )
                    }
                }
            }

            callback = networkCallback
            try {
                manager.requestNetwork(request, networkCallback, CONNECT_TIMEOUT_MS)
            } catch (error: Throwable) {
                continuation.resumeWithException(error)
            }

            continuation.invokeOnCancellation {
                runCatching { manager.unregisterNetworkCallback(networkCallback) }
            }
        }
    }

    /** Шлюз подключённой сети — это и есть телефон-хост. */
    fun gatewayOf(network: Network): String? {
        val linkProperties = connectivityManager?.getLinkProperties(network) ?: return null
        return linkProperties.routes
            .firstOrNull { it.isDefaultRoute }
            ?.gateway
            ?.hostAddress
    }

    fun disconnect() {
        callback?.let { runCatching { connectivityManager?.unregisterNetworkCallback(it) } }
        callback = null
        connectedNetwork = null
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 20_000
    }
}
