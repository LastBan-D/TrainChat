package dev.trainchat.connect

internal object ConnectionFailurePolicy {
    fun classify(error: Throwable): ConnectionFailureKind = when (error) {
        is SecurityException -> ConnectionFailureKind.PERMISSION
        is dev.trainchat.net.BleUnavailable -> ConnectionFailureKind.WIFI_OFF
        is ConnectionRejectedException, is ProtocolHandshakeTimeoutException -> ConnectionFailureKind.HANDSHAKE
        else -> ConnectionFailureKind.OTHER
    }
}
