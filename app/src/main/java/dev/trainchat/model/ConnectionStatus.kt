package dev.trainchat.model

/** Состояние комнаты, доступное UI, чату и сетевому слою. */
enum class ConnectionStatus {
    Idle,
    StartingHotspot,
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
