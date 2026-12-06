package dev.trainchat.net

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HotspotCredentials(
    val ssid: String,
    val passphrase: String,
)

/**
 * Хост: локальная точка доступа без выхода в интернет.
 *
 * `LocalOnlyHotspot` не требует ручных настроек и не трогает мобильный интернет
 * пользователя. После подключения гостя шлюзом этой сети является сам хост.
 */
class WifiHotspotController(private val context: Context) {

    private val handler = Handler(Looper.getMainLooper())
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    suspend fun start(): HotspotCredentials {
        val wifi = context.getSystemService(WifiManager::class.java)
            ?: error("Wi-Fi недоступен")

        return suspendCancellableCoroutine { continuation ->
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(newReservation: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = newReservation
                    val credentials = readCredentials(newReservation)
                    if (credentials == null) {
                        continuation.resumeWithException(
                            IllegalStateException("Не удалось получить параметры точки доступа"),
                        )
                    } else {
                        continuation.resume(credentials)
                    }
                }

                override fun onFailed(reason: Int) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IllegalStateException(describe(reason)),
                        )
                    }
                }

                override fun onStopped() {
                    reservation = null
                }
            }

            try {
                @Suppress("DEPRECATION")
                wifi.startLocalOnlyHotspot(callback, handler)
            } catch (error: Throwable) {
                continuation.resumeWithException(error)
            }

            continuation.invokeOnCancellation { stop() }
        }
    }

    fun stop() {
        runCatching { reservation?.close() }
        reservation = null
    }

    @Suppress("DEPRECATION")
    private fun readCredentials(
        reservation: WifiManager.LocalOnlyHotspotReservation,
    ): HotspotCredentials? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val configuration = reservation.softApConfiguration
            val passphrase = configuration.passphrase ?: return null
            val ssid = configuration.ssid ?: return null
            return HotspotCredentials(ssid = ssid, passphrase = passphrase)
        }

        val configuration = reservation.wifiConfiguration ?: return null
        val ssid = configuration.SSID ?: return null
        val passphrase = configuration.preSharedKey ?: return null
        return HotspotCredentials(ssid = ssid, passphrase = passphrase)
    }

    private fun describe(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL ->
            "Нет свободного канала для точки доступа"
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "Bluetooth и точка доступа несовместимы на этом телефоне"
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "Телефон запрещает создавать точку доступа"
        else -> "Не удалось создать точку доступа (код $reason)"
    }
}
