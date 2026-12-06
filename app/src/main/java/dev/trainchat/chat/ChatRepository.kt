package dev.trainchat.chat

import dev.trainchat.data.MessageStore
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Состояние переписки: отправка, приём, статусы доставки и непрочитанные.
 *
 * Хранение пока в памяти; на следующем шаге сюда добавится Room + SQLCipher,
 * интерфейс от этого не изменится.
 */
@OptIn(FlowPreview::class)
class ChatRepository(
    private val transport: ChatTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val store: MessageStore? = null,
) {

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val seen = mutableSetOf<String>()
    private val pendingImages = mutableMapOf<String, Array<String?>>()
    private var job: Job? = null
    private var persistJob: Job? = null

    fun start() {
        if (job != null) return

        store?.let { messageStore ->
            persistJob = scope.launch(Dispatchers.IO) {
                val loaded = runCatching { messageStore.load() }.getOrDefault(emptyList())
                if (loaded.isNotEmpty() && _messages.value.isEmpty()) {
                    _messages.value = loaded.sortedWith(compareBy({ it.sentAtMillis }, { it.id }))
                    seen.addAll(loaded.map { it.id })
                }

                _messages
                    .debounce(PERSIST_DEBOUNCE_MS)
                    .collect { snapshot ->
                        runCatching {
                            messageStore.save(compactImages(snapshot.takeLast(MAX_STORED)))
                        }
                    }
            }
        }

        job = scope.launch {
            transport.incoming.collect { message ->
                when (message) {
                    is ChatMessageWire -> onIncoming(message)
                    is ChatAck -> onAck(message)
                    is ChatImageChunk -> onImageChunk(message)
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

    /** Отправка фотографии: большая картинка режется на части по лимиту кадра. */
    suspend fun sendImage(base64: String): ChatMessage? {
        if (base64.isBlank()) return null

        val message = ChatMessage(
            id = newId(),
            text = "",
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
            imageBase64 = base64,
        )
        append(message)

        val chunks = base64.chunked(IMAGE_CHUNK_CHARS)

        return try {
            transport.send(
                ChatMessageWire(
                    id = message.id,
                    text = "",
                    sentAtMillis = message.sentAtMillis,
                    imageChunks = chunks.size,
                ),
            )
            chunks.forEachIndexed { index, part ->
                transport.send(
                    ChatImageChunk(
                        messageId = message.id,
                        index = index,
                        total = chunks.size,
                        data = part,
                    ),
                )
            }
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
        persistJob?.cancel()
        job = null
        persistJob = null
    }

    /** Полная очистка истории (файл на диске тоже). */
    fun clear() {
        _messages.value = emptyList()
        _unread.value = 0
        seen.clear()
        pendingImages.clear()
        store?.let { messageStore ->
            scope.launch(Dispatchers.IO) { runCatching { messageStore.clear() } }
        }
    }

    private suspend fun onIncoming(wire: ChatMessageWire) {
        if (!seen.add(wire.id)) return

        if (wire.imageChunks != null && wire.imageChunks > 0) {
            pendingImages[wire.id] = arrayOfNulls(wire.imageChunks)
        }

        append(
            ChatMessage(
                id = wire.id,
                text = wire.text,
                sentAtMillis = wire.sentAtMillis,
                isMine = false,
                status = MessageStatus.Delivered,
                replyTo = wire.replyTo,
                imageBase64 = wire.imageBase64,
            ),
        )
        _unread.value += 1
        runCatching { transport.send(ChatAck(id = wire.id)) }
    }

    private fun onAck(ack: ChatAck) {
        updateStatus(ack.id, if (ack.read) MessageStatus.Read else MessageStatus.Delivered)
    }

    private fun onImageChunk(chunk: ChatImageChunk) {
        val slots = pendingImages[chunk.messageId] ?: return
        if (chunk.index !in slots.indices) return

        slots[chunk.index] = chunk.data
        if (slots.all { it != null }) {
            val assembled = slots.joinToString(separator = "") { it.orEmpty() }
            pendingImages.remove(chunk.messageId)
            _messages.value = _messages.value.map { message ->
                if (message.id == chunk.messageId) {
                    message.copy(imageBase64 = assembled)
                } else {
                    message
                }
            }
        }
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

    /** В истории держим только последние фото, иначе файл растёт до десятков МБ. */
    private fun compactImages(messages: List<ChatMessage>): List<ChatMessage> {
        var kept = 0
        return messages.asReversed().map { message ->
            if (message.imageBase64 == null) {
                message
            } else {
                kept++
                if (kept <= MAX_STORED_IMAGES) message else message.copy(imageBase64 = null)
            }
        }.asReversed()
    }

    private companion object {
        const val MAX_STORED = 200
        const val MAX_STORED_IMAGES = 10
        const val PERSIST_DEBOUNCE_MS = 1_000L
        const val IMAGE_CHUNK_CHARS = 40_000
    }
}
