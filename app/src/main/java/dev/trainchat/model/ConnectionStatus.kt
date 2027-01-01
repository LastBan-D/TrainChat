package dev.trainchat.model

/** Состояние комнаты, доступное UI, чату и сетевому слою. */
enum class ConnectionStatus {
    Idle,
    StartingBle,
    Hosting,
    Searching,
    Connecting,
    Handshaking,
    Connected,
    WaitingApproval,
    Reconnecting,
    RoomClosed,
    Failed,
}
