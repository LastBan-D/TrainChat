package dev.trainchat.ui

import dev.trainchat.connect.ConnectionStatus

/**
 * Решение о конце сессии для `AppNavHost`.
 *
 * Вынесено из composable, чтобы покрыть unit-тестами без Compose:
 * была ли активная сессия и уходить ли на Home. Для `RoomClosed`
 * навигация всегда сопровождается тостом и `disconnect()` — это один
 * флаг, а не два независимых решения.
 */
data class SessionEndDecision(
    val newSessionWasActive: Boolean,
    val navigateHome: Boolean,
    val showRoomClosedToast: Boolean,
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

    return SessionEndDecision(
        newSessionWasActive = wasActive,
        navigateHome = ended,
        // RoomClosed всегда конец: toast + disconnect + Home.
        showRoomClosedToast = status == ConnectionStatus.RoomClosed,
    )
}
