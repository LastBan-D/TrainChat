package dev.trainchat.chat

import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import kotlinx.coroutines.flow.Flow

/**
 * То, что нужно чату от транспорта: поток сообщений и отправка.
 *
 * В приложении это `MessageSession` поверх шифрованного канала; в тестах —
 * простая заглушка. Чат не знает ни про Bluetooth, ни про шифрование.
 */
interface ChatTransport {
    val incoming: Flow<Message>
    suspend fun send(message: Message)
}

class MessageSessionTransport(private val session: MessageSession) : ChatTransport {
    override val incoming: Flow<Message> = session.messages
    override suspend fun send(message: Message) = session.send(message)
}
