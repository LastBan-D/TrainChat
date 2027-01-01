package dev.trainchat.connect

internal object ConnectionFailurePolicy {
    fun classify(error: Throwable): ConnectionFailureKind = when (error) {
        is SecurityException -> ConnectionFailureKind.PERMISSION
        is dev.trainchat.net.BleUnavailable -> ConnectionFailureKind.BLE_UNAVAILABLE
        is ConnectionRejectedException, is ProtocolHandshakeTimeoutException -> ConnectionFailureKind.HANDSHAKE
        else -> ConnectionFailureKind.OTHER
    }
}
