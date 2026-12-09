package dev.trainchat.ui

import dev.trainchat.connect.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Решение конца сессии из `AppNavHost`: чистая функция без Compose.
 */
class SessionEndDeciderTest {

    @Test
    fun `room closed always navigates home with toast and disconnect`() {
        val decision = decideSessionEnd(previousWasActive = false, status = ConnectionStatus.RoomClosed)
        assertEquals(false, decision.newSessionWasActive)
        assertEquals(true, decision.navigateHome)
        assertEquals(true, decision.showRoomClosedToast)
        assertEquals(true, decision.doDisconnect)
    }

    @Test
    fun `idle after active navigates home without toast`() {
        val decision = decideSessionEnd(previousWasActive = true, status = ConnectionStatus.Idle)
        assertEquals(false, decision.newSessionWasActive)
        assertEquals(true, decision.navigateHome)
        assertEquals(false, decision.showRoomClosedToast)
        assertEquals(false, decision.doDisconnect)
    }

    @Test
    fun `idle without prior session does nothing`() {
        val decision = decideSessionEnd(previousWasActive = false, status = ConnectionStatus.Idle)
        assertEquals(false, decision.newSessionWasActive)
        assertEquals(false, decision.navigateHome)
        assertEquals(false, decision.showRoomClosedToast)
        assertEquals(false, decision.doDisconnect)
    }

    @Test
    fun `failed clears active flag and does not navigate`() {
        val decision = decideSessionEnd(previousWasActive = true, status = ConnectionStatus.Failed)
        assertEquals(false, decision.newSessionWasActive)
        assertEquals(false, decision.navigateHome)
        assertEquals(false, decision.showRoomClosedToast)
        assertEquals(false, decision.doDisconnect)
    }

    @Test
    fun `connected marks session active`() {
        val decision = decideSessionEnd(previousWasActive = false, status = ConnectionStatus.Connected)
        assertEquals(true, decision.newSessionWasActive)
        assertEquals(false, decision.navigateHome)
    }

    @Test
    fun `repeated idle stays idle`() {
        val first = decideSessionEnd(previousWasActive = true, status = ConnectionStatus.Idle)
        val second = decideSessionEnd(
            previousWasActive = first.newSessionWasActive,
            status = ConnectionStatus.Idle,
        )
        assertEquals(false, second.navigateHome)
        assertEquals(false, second.newSessionWasActive)
    }
}
