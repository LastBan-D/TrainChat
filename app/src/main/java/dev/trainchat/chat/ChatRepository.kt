package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatMessageWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Состояние переписки: отправка, приём, статусы доставки и непрочитанные.
 *
 * Хранение пока в памяти; на следующем шаге сюда добавится Room + SQLCipher,
 * интерфейс от этого не изменится.
 */
class ChatRepository(
    private val transport: ChatTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val seen = mutableSetOf<String>()
    private var job: Job? = null

    fun start() {
        if (job != null) return
        job = scope.launch {
            transport.incoming.collect { message ->
                when (message) {
                    is ChatMessageWire -> onIncoming(message)
                    is ChatAck -> onAck(message)
                    else -> Unit
                }
            }
        }
    }

    /** @return отправленное сообщение с итоговым статусом либо null для пустой строки. */
    suspend fun send(text: String): ChatMessage? {
        val body = text.trim()
        if (body.isEmpty()) return null

        val message = ChatMessage(
            id = newId(),
            text = body,
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
        )
        append(message)

        return try {
            transport.send(
                ChatMessageWire(
                    id = message.id,
                    text = message.text,
                    sentAtMillis = message.sentAtMillis,
                ),
            )
            updateStatus(message.id, MessageStatus.Sent)
            message.copy(status = MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            updateStatus(message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Открыли чат: сбрасываем бейдж и подтверждаем прочтение собеседнику. */
    suspend fun markRead() {
        _unread.value = 0
        _messages.value
            .filter { !it.isMine && it.status != MessageStatus.Read }
            .forEach { message ->
                updateStatus(message.id, MessageStatus.Read)
                runCatching { transport.send(ChatAck(id = message.id, read = true)) }
            }
    }

    fun close() {
        job?.cancel()
        job = null
    }

    private suspend fun onIncoming(wire: ChatMessageWire) {
        if (!seen.add(wire.id)) return

        append(
            ChatMessage(
                id = wire.id,
                text = wire.text,
                sentAtMillis = wire.sentAtMillis,
                isMine = false,
                status = MessageStatus.Delivered,
                replyTo = wire.replyTo,
            ),
        )
        _unread.value += 1
        runCatching { transport.send(ChatAck(id = wire.id)) }
    }

    private fun onAck(ack: ChatAck) {
        updateStatus(ack.id, if (ack.read) MessageStatus.Read else MessageStatus.Delivered)
    }

    private fun append(message: ChatMessage) {
        if (message.isMine) seen.add(message.id)
        _messages.value = (_messages.value + message)
            .sortedWith(compareBy({ it.sentAtMillis }, { it.id }))
    }

    private fun updateStatus(id: String, status: MessageStatus) {
        _messages.value = _messages.value.map { message ->
            if (message.id == id) message.copy(status = status) else message
        }
    }
}
