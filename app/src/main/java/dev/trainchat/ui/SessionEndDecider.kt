package dev.trainchat.ui

import dev.trainchat.connect.ConnectionStatus

/**
 * Решение о конце сессии для `AppNavHost`.
 *
 * Вынесено из composable, чтобы покрыть unit-тестами без Compose:
 * какая была активность, нужен ли toast, нужен ли `disconnect()`
 * и уходить ли на Home.
 */
data class SessionEndDecision(
    val newSessionWasActive: Boolean,
    val navigateHome: Boolean,
    val showRoomClosedToast: Boolean,
    val doDisconnect: Boolean,
)

fun decideSessionEnd(
    previousWasActive: Boolean,
    status: ConnectionStatus,
): SessionEndDecision {
    val active = when (status) {
        ConnectionStatus.Idle,
        ConnectionStatus.RoomClosed,
        ConnectionStatus.Failed,
        -> false

        else -> true
    }
    var wasActive = previousWasActive
    if (active) wasActive = true
    if (status == ConnectionStatus.Failed) wasActive = false

    val ended = status == ConnectionStatus.RoomClosed ||
        (status == ConnectionStatus.Idle && wasActive)
    if (ended) wasActive = false

    val isRoomClosed = status == ConnectionStatus.RoomClosed
    return SessionEndDecision(
        newSessionWasActive = wasActive,
        navigateHome = ended,
        // RoomClosed всегда считается концом: toast + disconnect + Home.
        showRoomClosedToast = isRoomClosed,
        doDisconnect = isRoomClosed,
    )
}
