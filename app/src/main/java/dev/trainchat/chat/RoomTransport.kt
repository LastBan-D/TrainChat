package dev.trainchat.chat

import dev.trainchat.proto.Message
import kotlinx.coroutines.flow.Flow

/** Порт чата к активному транспорту комнаты. */
interface RoomTransport {
    val incoming: Flow<Message>
    suspend fun send(message: Message)

    /** Привязка подписей к комнате; тестовым транспортам можно не реализовывать. */
    fun setRoomId(roomId: String) = Unit
}

/** @deprecated use [RoomTransport]. */
@Deprecated("Use RoomTransport")
typealias ChatTransport = RoomTransport
