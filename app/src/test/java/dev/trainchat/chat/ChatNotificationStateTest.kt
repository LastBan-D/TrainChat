package dev.trainchat.chat

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatNotificationStateTest {
    @Test
    fun `latest received ignores outgoing and system messages`() {
        val state = object : ChatNotificationState {
            override val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
            override val unread = MutableStateFlow(0)
            override val currentRoomId: String? = null
        }
        assertNull(state.latestReceivedId)
        val incoming = ChatMessage("incoming", "hello", 1, false, MessageStatus.Delivered)
        state.messages.value = listOf(
            incoming,
            incoming.copy(id = "outgoing", isMine = true),
            incoming.copy(id = "system", isSystem = true),
        )
        assertEquals("incoming", state.latestReceivedId)
        state.messages.value = listOf(incoming.copy(isMine = true), incoming.copy(isSystem = true))
        assertNull(state.latestReceivedId)
    }
}
