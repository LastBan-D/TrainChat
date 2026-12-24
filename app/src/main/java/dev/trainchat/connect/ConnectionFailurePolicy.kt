package dev.trainchat.connect

import dev.trainchat.R
import dev.trainchat.net.WifiErrorKind
import dev.trainchat.net.WifiRetryPolicy
import dev.trainchat.net.WifiSetupException

/** Pure failure mapping shared by connection flow and focused unit tests. */
internal object ConnectionFailurePolicy {
    fun isTransientWifiError(error: WifiSetupException): Boolean = when (error.kind) {
        WifiErrorKind.WIFI_OFF,
        WifiErrorKind.LOCATION_OFF,
        WifiErrorKind.NETWORK_UNAVAILABLE,
        WifiErrorKind.OTHER,
        -> true

        WifiErrorKind.PERMISSION,
        WifiErrorKind.INVALID_CONFIG,
        -> false
    }

    fun classify(error: Throwable): ConnectionFailureKind = when (error) {
        is WifiSetupException -> when (error.kind) {
            WifiErrorKind.PERMISSION -> ConnectionFailureKind.PERMISSION
            WifiErrorKind.LOCATION_OFF -> ConnectionFailureKind.LOCATION_OFF
            WifiErrorKind.WIFI_OFF -> ConnectionFailureKind.WIFI_OFF
            WifiErrorKind.NETWORK_UNAVAILABLE -> ConnectionFailureKind.NETWORK_UNAVAILABLE
            else -> ConnectionFailureKind.OTHER
        }

        is ConnectionRejectedException -> ConnectionFailureKind.HANDSHAKE
        is ProtocolHandshakeTimeoutException -> ConnectionFailureKind.HANDSHAKE
        else -> ConnectionFailureKind.OTHER
    }

    fun shouldGiveUp(error: WifiSetupException, failures: Int): Boolean = WifiRetryPolicy.shouldGiveUp(error.kind, failures)

    /** Localized user-facing card text for any Wi-Fi/hotspot setup failure. */
    fun wifiFailureMessageRes(kind: WifiErrorKind): Int = when (kind) {
        WifiErrorKind.PERMISSION -> R.string.connection_wifi_permission
        WifiErrorKind.LOCATION_OFF -> R.string.connection_wifi_location_off
        WifiErrorKind.WIFI_OFF -> R.string.connection_wifi_off
        WifiErrorKind.NETWORK_UNAVAILABLE -> R.string.connection_wifi_give_up
        WifiErrorKind.INVALID_CONFIG -> R.string.connection_wifi_invalid
        WifiErrorKind.OTHER -> R.string.connection_wifi_failed
    }
}
