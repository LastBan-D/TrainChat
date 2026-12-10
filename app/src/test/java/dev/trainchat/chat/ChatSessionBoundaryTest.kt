package dev.trainchat.chat

import dev.trainchat.connect.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatSessionBoundaryTest {

    @Test
    fun `idle closed and failed start a new session`() {
        assertEquals(500L, ChatSessionBoundary.next(100L, ConnectionStatus.Idle, 500L))
        assertEquals(500L, ChatSessionBoundary.next(100L, ConnectionStatus.RoomClosed, 500L))
        assertEquals(500L, ChatSessionBoundary.next(100L, ConnectionStatus.Failed, 500L))
    }

    @Test
    fun `hosting without a peer is a new session boundary`() {
        // Хост: Connected (гость A) → гость ушёл → Hosting → Connected (гость B).
        // Сообщения, не ушедшие гостю A, не должны достаться гостю B.
        assertEquals(700L, ChatSessionBoundary.next(100L, ConnectionStatus.Hosting, 700L))
        assertEquals(700L, ChatSessionBoundary.next(100L, ConnectionStatus.StartingHotspot, 700L))
    }

    @Test
    fun `connected keeps the boundary so messages typed while connecting are retried`() {
        assertEquals(100L, ChatSessionBoundary.next(100L, ConnectionStatus.Connected, 700L))
    }

    @Test
    fun `first connection sets the boundary if it was not set`() {
        assertEquals(700L, ChatSessionBoundary.next(0L, ConnectionStatus.Connected, 700L))
    }

    @Test
    fun `connecting and reconnecting keep the boundary`() {
        assertEquals(100L, ChatSessionBoundary.next(100L, ConnectionStatus.Connecting, 700L))
        assertEquals(100L, ChatSessionBoundary.next(100L, ConnectionStatus.Reconnecting, 700L))
        assertEquals(100L, ChatSessionBoundary.next(100L, ConnectionStatus.Handshaking, 700L))
    }
}
