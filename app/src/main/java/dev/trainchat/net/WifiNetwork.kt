package dev.trainchat.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.location.LocationManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class WifiErrorKind {
    PERMISSION,
    LOCATION_OFF,
    WIFI_OFF,
    NETWORK_UNAVAILABLE,
    INVALID_CONFIG,
    OTHER,
}

class WifiSetupException(
    message: String,
    cause: Throwable? = null,
    val kind: WifiErrorKind = WifiErrorKind.OTHER,
) : Exception(message, cause)

data class HotspotCredentials(
    val ssid: String,
    val passphrase: String,
)

/** Какие runtime-разрешения нужны для Wi-Fi API на этой версии Android. */
object WifiPermissions {

    fun required(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION,
            )
        }

    fun allGranted(context: Context): Boolean = required().all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * Local-only hotspot: точка доступа без интернета, которую поднимает хост.
 *
 * Разрешение требуется только на время жизни reservation. `stop()` обязателен
 * при закрытии комнаты, иначе Android продолжит держать точку доступа.
 */
class WifiHotspotController(context: Context) {

    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(WifiManager::class.java)
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    suspend fun start(): HotspotCredentials {
        reservation?.let { return credentials(it) }
        val manager = wifiManager
            ?: throw WifiSetupException("Wi-Fi менеджер недоступен на этом устройстве")

        if (!WifiPermissions.allGranted(appContext)) {
            throw WifiSetupException(
                "Нет разрешения на создание точки доступа Wi-Fi",
                kind = WifiErrorKind.PERMISSION,
            )
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            val location = appContext.getSystemService(LocationManager::class.java)
            if (location?.isLocationEnabled == false) {
                throw WifiSetupException(
                    "Включите определение местоположения для точки доступа",
                    kind = WifiErrorKind.LOCATION_OFF,
                )
            }
        }

        return suspendCancellableCoroutine { continuation ->
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(started: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = started
                    val result = runCatching { credentials(started) }
                    if (!continuation.isActive) {
                        started.close()
                        reservation = null
                        return
                    }
                    result.onSuccess { continuation.resume(it) }
                        .onFailure {
                            started.close()
                            reservation = null
                            continuation.resumeWithException(
                                WifiSetupException("Не удалось прочитать параметры точки доступа", it),
                            )
                        }
                }

                override fun onStopped() {
                    reservation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            WifiSetupException("Точка доступа была остановлена системой"),
                        )
                    }
                }

                override fun onFailed(reason: Int) {
                    reservation = null
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            WifiSetupException("Не удалось создать точку доступа (код $reason)"),
                        )
                    }
                }
            }

            try {
                manager.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
            } catch (error: SecurityException) {
                continuation.resumeWithException(
                    WifiSetupException(
                        "Нет разрешения на создание точки доступа Wi-Fi",
                        error,
                        WifiErrorKind.PERMISSION,
                    ),
                )
            } catch (error: Throwable) {
                continuation.resumeWithException(
                    WifiSetupException("Не удалось запустить точку доступа", error),
                )
            }

            continuation.invokeOnCancellation {
                reservation?.close()
                reservation = null
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun credentials(reservation: WifiManager.LocalOnlyHotspotReservation): HotspotCredentials {
        val configuration: SoftApConfiguration = reservation.softApConfiguration
        val ssid = ssidOf(configuration)?.takeIf { it.isNotBlank() }
            ?: throw WifiSetupException("Точка доступа не сообщила SSID")
        val passphrase = configuration.passphrase?.takeIf { it.isNotBlank() }
            ?: throw WifiSetupException("Точка доступа не сообщила пароль")
        return HotspotCredentials(ssid = ssid, passphrase = passphrase)
    }

    @Suppress("DEPRECATION")
    private fun ssidOf(configuration: SoftApConfiguration): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            configuration.wifiSsid?.bytes?.toString(Charsets.UTF_8)
        } else {
            configuration.ssid
        }

    fun stop() {
        try {
            reservation?.close()
        } catch (_: Exception) {
            // reservation уже закрыт системой
        }
        reservation = null
    }
}

/**
 * Подключение к сети по SSID/паролю через `WifiNetworkSpecifier`.
 *
 * Система показывает пользователю диалог подтверждения; после `onAvailable`
 * возвращается [Network], к которому нужно привязать сокеты.
 */
class WifiConnector(context: Context) {

    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(ConnectivityManager::class.java)

    @Volatile
    private var callback: ConnectivityManager.NetworkCallback? = null

    // Пишутся в callback-потоке ConnectivityManager, читаются с Main:
    // без volatile Main мог бы видеть устаревшее значение и уходить
    // в лишнее переподключение.
    @Volatile
    private var currentNetwork: Network? = null

    @Volatile
    private var available = false

    @SuppressLint("MissingPermission")
    suspend fun connect(ssid: String, passphrase: String, timeoutMs: Int = 30_000): Network {
        val manager = connectivityManager
            ?: throw WifiSetupException("ConnectivityManager недоступен")

        // Проверка до вызова requestNetwork: без неё системный вызов бросает
        // SecurityException даже после того, как гость уже отсканировал QR.
        if (!WifiPermissions.allGranted(appContext)) {
            throw WifiSetupException(
                "Нет разрешения на подключение к Wi-Fi",
                kind = WifiErrorKind.PERMISSION,
            )
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S_V2) {
            val location = appContext.getSystemService(LocationManager::class.java)
            if (location?.isLocationEnabled == false) {
                throw WifiSetupException(
                    "Включите определение местоположения для подключения к Wi-Fi",
                    kind = WifiErrorKind.LOCATION_OFF,
                )
            }
        }
        val wifiManager = appContext.getSystemService(WifiManager::class.java)
        if (wifiManager?.isWifiEnabled == false) {
            throw WifiSetupException(
                "Включите Wi-Fi для подключения к комнате",
                kind = WifiErrorKind.WIFI_OFF,
            )
        }

        release()

        val first = try {
            requestNetwork(manager, buildRequest(ssid, passphrase, wpa3 = false), timeoutMs)
        } catch (error: WifiSetupException) {
            if (error.kind == WifiErrorKind.NETWORK_UNAVAILABLE) {
                // Некоторые точки доступа поднимаются в WPA3/WPA2-transition.
                release()
                requestNetwork(manager, buildRequest(ssid, passphrase, wpa3 = true), timeoutMs)
            } else {
                throw error
            }
        }
        return first
    }

    private fun buildRequest(ssid: String, passphrase: String, wpa3: Boolean): NetworkRequest {
        val specifier = try {
            WifiNetworkSpecifier.Builder().setSsid(ssid).let {
                if (wpa3) {
                    it.setWpa3Passphrase(passphrase)
                } else {
                    it.setWpa2Passphrase(passphrase)
                }
            }.build()
        } catch (error: IllegalArgumentException) {
            throw WifiSetupException(
                "Некорректные SSID или пароль Wi-Fi",
                error,
                WifiErrorKind.INVALID_CONFIG,
            )
        }
        return NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(specifier)
            .build()
    }

    private suspend fun requestNetwork(
        manager: ConnectivityManager,
        request: NetworkRequest,
        timeoutMs: Int,
    ): Network = suspendCancellableCoroutine { continuation ->
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                currentNetwork = network
                available = true
                if (continuation.isActive) continuation.resume(network)
            }

            override fun onUnavailable() {
                available = false
                currentNetwork = null
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        WifiSetupException(
                            "Сеть не найдена или пользователь отклонил подключение",
                            kind = WifiErrorKind.NETWORK_UNAVAILABLE,
                        ),
                    )
                }
            }

            override fun onLost(network: Network) {
                if (currentNetwork == network) {
                    available = false
                    currentNetwork = null
                }
            }
        }

        callback = networkCallback
        try {
            manager.requestNetwork(request, networkCallback, timeoutMs)
        } catch (error: SecurityException) {
            callback = null
            android.util.Log.e("TrainChatWifi", "requestNetwork SecurityException", error)
            if (continuation.isActive) {
                continuation.resumeWithException(
                    WifiSetupException(
                        "Нет разрешения на подключение к Wi-Fi",
                        error,
                        WifiErrorKind.PERMISSION,
                    ),
                )
            }
        } catch (error: Throwable) {
            callback = null
            if (continuation.isActive) {
                continuation.resumeWithException(
                    WifiSetupException("Не удалось запросить Wi-Fi сеть", error),
                )
            }
        }

        continuation.invokeOnCancellation { release() }
    }

    fun isAvailable(network: Network): Boolean = available && currentNetwork == network

    /** Адрес шлюза точки доступа — обычно это хост. */
    fun gateway(network: Network): String? {
        val manager = connectivityManager ?: return null
        val properties: LinkProperties = runCatching { manager.getLinkProperties(network) }
            .getOrNull() ?: return null

        val routeGateway = properties.routes
            .asSequence()
            .filter { it.isDefaultRoute }
            .mapNotNull { it.gateway as? Inet4Address }
            .firstOrNull()
        if (routeGateway != null) return routeGateway.hostAddress

        return properties.dhcpServerAddress?.hostAddress
    }

    fun release() {
        try {
            callback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
            // callback уже снят системой
        }
        callback = null
        currentNetwork = null
        available = false
    }
}
