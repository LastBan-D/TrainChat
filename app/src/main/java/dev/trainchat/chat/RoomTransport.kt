package dev.trainchat.chat

import dev.trainchat.proto.Message
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** A decoded frame together with the room whose signing context accepted it. */
data class RoomIncomingEvent(val roomId: String?, val message: Message)

/** Порт чата к активному транспорту комнаты. */
interface RoomTransport {
    fun soleRecipient(): String? = null
    val requiresRecipient: Boolean get() = false
    val incoming: Flow<Message>

    /** Tagged by transports that can bind each decoded frame to a room. */
    val incomingEvents: Flow<RoomIncomingEvent>
        get() = incoming.map { RoomIncomingEvent(null, it) }
    suspend fun send(message: Message)

    /** Привязка подписей к комнате; тестовым транспортам можно не реализовывать. */
    fun setRoomId(roomId: String) = Unit
}

/** A delete frame can only be sent to the peer that owned the original message. */
interface PeerTargetedRoomTransport {
    suspend fun sendToPeer(message: Message, recipientKey: String)
}
