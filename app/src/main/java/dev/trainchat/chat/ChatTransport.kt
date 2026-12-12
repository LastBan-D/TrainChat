package dev.trainchat.chat

import dev.trainchat.proto.Message
import kotlinx.coroutines.flow.Flow

/**
 * То, что нужно чату от транспорта: поток сообщений и отправка.
 *
 * В приложении это `MessageSession` поверх шифрованного канала; в тестах —
 * простая заглушка. Чат не знает ни про сеть, ни про шифрование.
 */
interface ChatTransport {
    val incoming: Flow<Message>
    suspend fun send(message: Message)

    /** Привязка подписей к комнате; тестовым транспортам можно не реализовывать. */
    fun setRoomId(roomId: String) = Unit
}
