package dev.trainchat.connect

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
        else -> ConnectionFailureKind.OTHER
    }

    fun shouldGiveUp(error: WifiSetupException, failures: Int): Boolean = WifiRetryPolicy.shouldGiveUp(error.kind, failures)
}
