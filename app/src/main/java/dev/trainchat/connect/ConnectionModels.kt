package dev.trainchat.connect

import dev.trainchat.proto.DeviceInfo

typealias ConnectionStatus = dev.trainchat.model.ConnectionStatus

enum class ConnectionFailureKind {
    NONE,
    PERMISSION,
    LOCATION_OFF,
    BLE_UNAVAILABLE,
    NETWORK_UNAVAILABLE,
    HOST_NOT_FOUND,
    HANDSHAKE,
    ROOM_CLOSED,
    JOIN_REJECTED,
    OTHER,
}

data class ConnectionFailure(
    val kind: ConnectionFailureKind,
    val message: String,
)

/** Гость, ожидающий подтверждения входа на хосте. */
data class JoinRequest(val peer: DeviceInfo)

/** Рукопожатие не удалось: неверный ключ, версия или отказ собеседника. */
class ConnectionRejectedException(message: String, cause: Throwable? = null) : Exception(message, cause)
