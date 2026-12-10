package dev.trainchat.chat

import dev.trainchat.connect.ConnectionStatus

/**
 * Граница текущей чат-сессии: сообщения, оставшиеся `Failed` раньше неё,
 * не досылаются новому собеседнику.
 *
 * Границей считается конец предыдущей сессии (Idle/RoomClosed/Failed)
 * и состояние «комната без собеседника» (StartingHotspot/Hosting): у хоста
 * после ухода гостя статус становится `Hosting`, и следующее подключение
 * уже относится к новой сессии.
 *
 * `Connected` границу не сдвигает: иначе сообщения, набранные гостем
 * во время `Connecting`/рукопожатия, считались бы «прошлой сессией»
 * и никогда не досылались.
 *
 * Осознанный размен (privacy first): граница двигается и на `Failed`,
 * поэтому сообщение, упавшее до терминального `Failed` (например,
 * в `Reconnecting`, после чего Wi-Fi сдался), автоматически не досылается
 * при повторном входе в ту же комнату — только тапом по баблу. Иначе
 * невозможно гарантировать, что оно не уйдёт в другую комнату.
 */
object ChatSessionBoundary {

    fun next(current: Long, status: ConnectionStatus, now: Long): Long = when (status) {
        ConnectionStatus.Idle,
        ConnectionStatus.RoomClosed,
        ConnectionStatus.Failed,
        ConnectionStatus.StartingHotspot,
        ConnectionStatus.Hosting,
        -> now

        ConnectionStatus.Connected -> if (current == 0L) now else current

        // Текущая сессия продолжается: границу не сдвигаем.
        ConnectionStatus.Searching,
        ConnectionStatus.Connecting,
        ConnectionStatus.Handshaking,
        ConnectionStatus.WaitingApproval,
        ConnectionStatus.Reconnecting,
        -> current
    }
}
