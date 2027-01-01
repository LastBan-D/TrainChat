package dev.trainchat.net

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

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

    fun required(): Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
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
    private val lock = Any()
    private var attempt: Any? = null
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    @Suppress("LongMethod", "ThrowsCount")
    suspend fun start(onLost: (WifiSetupException) -> Unit = {}): HotspotCredentials {
        synchronized(lock) { reservation }?.let { return credentials(it) }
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
            val owner = Any()
            val accepted = synchronized(lock) {
                if (attempt != null) {
                    false
                } else {
                    attempt = owner
                    true
                }
            }
            if (!accepted) {
                continuation.resumeWithException(WifiSetupException("Точка доступа уже запускается"))
                return@suspendCancellableCoroutine
            }
            continuation.invokeOnCancellation { release(owner) }
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(started: WifiManager.LocalOnlyHotspotReservation) {
                    val retained = synchronized(lock) {
                        if (attempt != owner || !continuation.isActive) {
                            false
                        } else {
                            reservation = started
                            true
                        }
                    }
                    if (!retained) {
                        started.close()
                        if (continuation.isActive) {
                            continuation.resumeWithException(WifiSetupException("Запуск точки доступа отменён"))
                        }
                        return
                    }
                    runCatching { credentials(started) }.onSuccess { continuation.resume(it) }
                        .onFailure {
                            release(owner)
                            continuation.resumeWithException(
                                WifiSetupException("Не удалось прочитать параметры точки доступа", it),
                            )
                        }
                }

                private fun reportFailure(error: WifiSetupException) {
                    val wasStarted = synchronized(lock) {
                        if (attempt != owner) return
                        val wasStarted = reservation != null
                        reservation = null
                        attempt = null
                        wasStarted
                    }
                    if (continuation.isActive) {
                        continuation.resumeWithException(error)
                    } else if (wasStarted) {
                        onLost(error)
                    }
                }

                override fun onStopped() = reportFailure(WifiSetupException("Точка доступа была остановлена системой"))

                override fun onFailed(reason: Int) {
                    reportFailure(WifiSetupException("Не удалось создать точку доступа (код $reason)"))
                }
            }

            runCatching { manager.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper())) }.onFailure { error ->
                if (error is Error) throw error
                if (error is SecurityException) {
                    release(owner)
                    continuation.resumeWithException(
                        WifiSetupException(
                            "Нет разрешения на создание точки доступа Wi-Fi",
                            error,
                            WifiErrorKind.PERMISSION,
                        ),
                    )
                } else {
                    release(owner)
                    continuation.resumeWithException(
                        WifiSetupException("Не удалось запустить точку доступа", error),
                    )
                }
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
    private fun ssidOf(configuration: SoftApConfiguration): String? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        configuration.wifiSsid?.bytes?.toString(Charsets.UTF_8)
    } else {
        configuration.ssid
    }

    fun stop() = release()

    private fun release(owner: Any? = null) {
        val current = synchronized(lock) {
            if (owner != null && attempt != owner) return
            val current = reservation
            reservation = null
            attempt = null
            current
        }
        try {
            current?.close()
        } catch (_: Exception) {
            // reservation уже закрыт системой
        }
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
        checkRadiosEnabled()
        return requestNetwork(manager, buildRequest(ssid, passphrase), timeoutMs)
    }

    private fun checkRadiosEnabled() {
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

        // Android сообщает одинаковую NETWORK_UNAVAILABLE для отмены
        // пользователем и для несовместимого security type. Не открываем
        // второй (WPA3) системный диалог автоматически: повтор выполняется
        // только по явному действию пользователя на карточке ошибки.
    }

    private fun buildRequest(ssid: String, passphrase: String): NetworkRequest {
        val specifier = try {
            WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(passphrase).build()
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
                synchronized(this@WifiConnector) {
                    if (callback !== this || !continuation.isActive) return
                    currentNetwork = network
                    available = true
                    continuation.resume(network)
                }
            }

            override fun onUnavailable() {
                synchronized(this@WifiConnector) {
                    if (callback !== this) return
                    available = false
                    currentNetwork = null
                }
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
                synchronized(this@WifiConnector) {
                    if (callback === this && currentNetwork == network) {
                        available = false
                        currentNetwork = null
                    }
                }
            }
        }

        synchronized(this) { callback = networkCallback }
        runCatching { manager.requestNetwork(request, networkCallback, timeoutMs) }.onFailure { error ->
            if (error is Error) throw error
            if (error is SecurityException) {
                releaseIfOwner(networkCallback)
                android.util.Log.e("TrainChatWifi", "requestNetwork denied (${error.javaClass.simpleName})")
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        WifiSetupException(
                            "Нет разрешения на подключение к Wi-Fi",
                            error,
                            WifiErrorKind.PERMISSION,
                        ),
                    )
                }
            } else {
                releaseIfOwner(networkCallback)
                if (continuation.isActive) {
                    continuation.resumeWithException(
                        WifiSetupException("Не удалось запросить Wi-Fi сеть", error),
                    )
                }
            }
        }

        continuation.invokeOnCancellation { releaseIfOwner(networkCallback) }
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

    @Synchronized
    private fun releaseIfOwner(owner: ConnectivityManager.NetworkCallback) {
        if (callback === owner) release()
    }

    @Synchronized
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
