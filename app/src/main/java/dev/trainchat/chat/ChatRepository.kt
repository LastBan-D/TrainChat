package dev.trainchat.chat

import dev.trainchat.util.bestEffort
import dev.trainchat.data.MessageStore
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.Typing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val localId: String = "local",
    private val localName: String = "Я",
) {

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _unread = MutableStateFlow(0)
    val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _peerTyping = MutableStateFlow(false)
    val peerTyping: StateFlow<Boolean> = _peerTyping.asStateFlow()

    private val seen = mutableSetOf<String>()
    private val pendingImages = mutableMapOf<String, Array<String?>>()
    private val pendingTimeouts = mutableMapOf<String, Job>()
    private var job: Job? = null
    private var persistJob: Job? = null
    private var typingStopJob: Job? = null
    private var typingExpireJob: Job? = null
    private var lastTypingSentAt = -10_000L

    /** Поколение истории: очистка отменяет устаревшую асинхронную загрузку. */
    @Volatile
    private var historyGeneration = 0

    fun start() {
        if (job != null) return

        val generation = historyGeneration
        store?.let { messageStore ->
            persistJob = scope.launch(Dispatchers.IO) {
                val loaded = runCatching { messageStore.load() }.getOrDefault(emptyList())
                if (loaded.isNotEmpty()) {
                    withContext(Dispatchers.Main.immediate) {
                        // Проверяем поколение уже под main: между загрузкой и
                        // применением мог пройти clear(), и он должен победить.
                        if (generation != historyGeneration) return@withContext
                        // Не отбрасываем историю, если пользователь успел
                        // отправить сообщение: сливаем по id, свежие в памяти
                        // побеждают загруженные с диска.
                        val mergedAll = (loaded + _messages.value)
                            .associateBy { it.id }
                            .values
                            .sortedWith(compareBy({ it.sentAtMillis }, { it.id }))
                        // Окно в памяти должно остаться прежним: иначе после
                        // восстановления список раздувается до диска + памяти.
                        val merged = mergedAll.takeLast(MAX_IN_MEMORY)
                        _messages.value = merged
                        seen.addAll(merged.map { it.id })
                        // Восстанавливаем бейдж непрочитанных после смерти процесса.
                        // Системные события («гость присоединился») не считаем.
                        _unread.value = merged.count {
                            !it.isMine && !it.isSystem && it.status != MessageStatus.Read
                        }
                    }
                }

                _messages
                    .debounce(PERSIST_DEBOUNCE_MS)
                    .collect { snapshot ->
                        bestEffort {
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
                    is Typing -> onTyping(message.active)
                    is ChatEdit -> onEdit(message)
                    is ChatDelete -> onDelete(message.id, message.senderId)
                    is Reaction -> onReaction(message)
                    is SystemEvent -> onSystem(message)
                    else -> Unit
                }
            }
        }
    }

    /** @return отправленное сообщение с итоговым статусом либо null для пустой/слишком длинной строки. */
    suspend fun send(text: String, replyTo: String? = null): ChatMessage? {
        val body = text.trim()
        if (body.isEmpty() || body.length > MAX_TEXT_CHARS) return null

        val message = ChatMessage(
            id = newId(),
            text = body,
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
            replyTo = replyTo,
            senderId = localId,
            senderName = localName,
        )
        append(message)

        return try {
            transport.send(
                ChatMessageWire(
                    id = message.id,
                    text = message.text,
                    sentAtMillis = message.sentAtMillis,
                    replyTo = replyTo,
                    senderId = localId,
                    senderName = localName,
                ),
            )
            updateStatus(message.id, MessageStatus.Sent)
            message.copy(status = MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            // Отмена (таймаут быстрого ответа/уход из приложения) не должна
            // оставлять вечный статус «отправляется»: разрешаем retry.
            updateStatus(message.id, MessageStatus.Failed)
            throw cancelled
        } catch (_: Throwable) {
            updateStatus(message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Отправка фотографии: большая картинка режется на части по лимиту кадра. */
    suspend fun sendImage(
        base64: String,
        caption: String = "",
        replyTo: String? = null,
    ): ChatMessage? {
        if (base64.isBlank() || base64.length > MAX_IMAGE_BASE64) return null

        val text = caption.trim().take(MAX_TEXT_CHARS)
        val message = ChatMessage(
            id = newId(),
            text = text,
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
            replyTo = replyTo,
            imageBase64 = base64,
            senderId = localId,
            senderName = localName,
        )
        append(message)

        val chunks = splitByUtf8Bytes(base64, IMAGE_CHUNK_BYTES)

        return try {
            transport.send(
                ChatMessageWire(
                    id = message.id,
                    text = text,
                    sentAtMillis = message.sentAtMillis,
                    replyTo = replyTo,
                    imageChunks = chunks.size,
                    senderId = localId,
                    senderName = localName,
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
            updateStatus(message.id, MessageStatus.Failed)
            throw cancelled
        } catch (error: Throwable) {
            updateStatus(message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Открыли чат: сбрасываем бейдж и подтверждаем прочтение собеседнику. */
    suspend fun markRead() {
        _unread.value = 0
        _messages.value
            .filter { !it.isMine && !it.isSystem && it.status != MessageStatus.Read }
            .forEach { message ->
                updateStatus(message.id, MessageStatus.Read)
                bestEffort { transport.send(ChatAck(id = message.id, read = true)) }
            }
    }

    fun close() {
        job?.cancel()
        persistJob?.cancel()
        typingStopJob?.cancel()
        typingExpireJob?.cancel()
        job = null
        persistJob = null
    }

    /** Полная очистка истории (файл на диске тоже). */
    fun clear() {
        // Устаревшая загрузка, начатая до очистки, не должна вернуть историю.
        historyGeneration += 1
        _messages.value = emptyList()
        _unread.value = 0
        _peerTyping.value = false
        seen.clear()
        pendingImages.clear()
        pendingTimeouts.values.forEach { it.cancel() }
        pendingTimeouts.clear()
        typingStopJob?.cancel()
        typingExpireJob?.cancel()
        store?.let { messageStore ->
            scope.launch(Dispatchers.IO) { bestEffort { messageStore.clear() } }
        }
    }

    /** Вызывать на каждый ввод: не чаще раза в 2 с уходит «печатает». */
    fun notifyTyping() {
        val now = clock()
        if (now - lastTypingSentAt >= TYPING_SEND_INTERVAL_MS) {
            lastTypingSentAt = now
            scope.launch {
                bestEffort {
                    transport.send(Typing(active = true, senderId = localId, senderName = localName))
                }
            }
        }

        typingStopJob?.cancel()
        typingStopJob = scope.launch {
            delay(TYPING_STOP_MS)
            bestEffort {
                transport.send(Typing(active = false, senderId = localId, senderName = localName))
            }
        }
    }

    /** Редактирование своего текстового сообщения. */
    suspend fun edit(id: String, newText: String) {
        val trimmed = newText.trim()
        if (trimmed.isEmpty()) return

        val message = _messages.value.firstOrNull { it.id == id } ?: return
        if (!message.isMine || message.imageBase64 != null) return

        _messages.value = _messages.value.map {
            if (it.id == id) it.copy(text = trimmed) else it
        }
        bestEffort { transport.send(ChatEdit(id = id, text = trimmed, senderId = localId)) }
    }

    /**
     * После восстановления связи досылаем всё, что не ушло **в этой сессии**.
     *
     * @param sinceMillis начало текущей сессии: сообщения, оставшиеся
     *        `Failed` с прошлой комнаты, не должны уйти новому собеседнику.
     */
    suspend fun retryFailed(sinceMillis: Long = 0L) {
        _messages.value
            .filter {
                it.isMine &&
                    it.status == MessageStatus.Failed &&
                    it.sentAtMillis >= sinceMillis
            }
            .map { it.id }
            .forEach { retry(it) }
    }

    /** Повторная отправка «не отправленного» сообщения. */
    suspend fun retry(id: String) {
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        if (!message.isMine || message.status != MessageStatus.Failed) return

        updateStatus(id, MessageStatus.Sending)
        try {
            if (message.imageBase64 != null) {
                val chunks = splitByUtf8Bytes(message.imageBase64, IMAGE_CHUNK_BYTES)
                transport.send(
                    ChatMessageWire(
                        id = message.id,
                        text = message.text,
                        sentAtMillis = message.sentAtMillis,
                        replyTo = message.replyTo,
                        imageChunks = chunks.size,
                        senderId = localId,
                        senderName = localName,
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
            } else {
                transport.send(
                    ChatMessageWire(
                        id = message.id,
                        text = message.text,
                        sentAtMillis = message.sentAtMillis,
                        replyTo = message.replyTo,
                        senderId = localId,
                        senderName = localName,
                    ),
                )
            }
            updateStatus(id, MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            updateStatus(id, MessageStatus.Failed)
            throw cancelled
        } catch (_: Throwable) {
            updateStatus(id, MessageStatus.Failed)
        }
    }

    /** Удаление: своё сообщение удаляется и у собеседника, чужое — только локально. */
    suspend fun delete(id: String) {
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        removeMessage(id)
        if (message.isMine) {
            bestEffort { transport.send(ChatDelete(id = id, senderId = localId)) }
        }
    }

    private suspend fun onIncoming(wire: ChatMessageWire) {
        if (wire.id.isBlank() || wire.id.length > MAX_ID_CHARS) return
        if (wire.text.length > MAX_WIRE_TEXT_CHARS) return

        val isNew = seen.add(wire.id)
        val existing = if (isNew) null else _messages.value.firstOrNull { it.id == wire.id }

        // Повтор уже доставленного сообщения игнорируем. Исключение — фото,
        // которое не собралось: retry должен иметь право заново создать слоты.
        if (!isNew && (existing == null || existing.imageBase64 != null)) return

        val chunkCount = wire.imageChunks?.takeIf { it in 1..MAX_IMAGE_CHUNKS }

        if (isNew) {
            append(
                ChatMessage(
                    id = wire.id,
                    text = wire.text,
                    sentAtMillis = wire.sentAtMillis,
                    isMine = wire.senderId == localId,
                    status = MessageStatus.Delivered,
                    replyTo = wire.replyTo,
                    imageBase64 = wire.imageBase64,
                    senderId = wire.senderId,
                    senderName = wire.senderName,
                ),
            )
            _unread.value += 1
            bestEffort { transport.send(ChatAck(id = wire.id)) }
        } else if (chunkCount == null) {
            // Уже известное сообщение без валидного описания фото не чиним.
            return
        }

        if (chunkCount != null && (isNew || existing?.imageBase64 == null)) {
            // Ограничиваем число одновременных сборок: иначе поток заголовков
            // от собеседника может съесть память ещё до прихода самих чанков.
            if (pendingImages.size >= MAX_PENDING_IMAGES && !pendingImages.containsKey(wire.id)) {
                return
            }
            pendingImages[wire.id] = arrayOfNulls(chunkCount)
            pendingTimeouts.remove(wire.id)?.cancel()
            pendingTimeouts[wire.id] = scope.launch {
                delay(IMAGE_TRANSFER_TIMEOUT_MS)
                pendingImages.remove(wire.id)
                pendingTimeouts.remove(wire.id)
            }
        }
    }

    private fun onAck(ack: ChatAck) {
        if (ack.id.isBlank() || ack.id.length > MAX_ID_CHARS) return
        updateStatus(ack.id, if (ack.read) MessageStatus.Read else MessageStatus.Delivered)
    }

    private fun onTyping(active: Boolean) {
        _peerTyping.value = active
        typingExpireJob?.cancel()
        if (active) {
            typingExpireJob = scope.launch {
                delay(TYPING_EXPIRE_MS)
                _peerTyping.value = false
            }
        }
    }

    private fun onEdit(edit: ChatEdit) {
        if (edit.id.isBlank() || edit.id.length > MAX_ID_CHARS) return
        if (edit.text.length > MAX_WIRE_TEXT_CHARS) return
        val message = _messages.value.firstOrNull { it.id == edit.id } ?: return
        if (message.isMine) return
        if (edit.senderId != null && message.senderId != null && edit.senderId != message.senderId) return
        _messages.value = _messages.value.map {
            if (it.id == edit.id) it.copy(text = edit.text) else it
        }
    }

    private fun onDelete(id: String, senderId: String?) {
        if (id.isBlank() || id.length > MAX_ID_CHARS) return
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        if (message.isMine) return
        if (senderId != null && message.senderId != null && senderId != message.senderId) return
        removeMessage(id)
    }

    private fun removeMessage(id: String) {
        _messages.value = _messages.value.filterNot { it.id == id }
        pendingImages.remove(id)
    }

    suspend fun react(id: String, emoji: String) {
        if (emoji.isBlank() || emoji.length > 8) return
        val message = _messages.value.firstOrNull { it.id == id } ?: return
        val updated = message.reactions.toMutableMap()
        updated[emoji] = (updated[emoji] ?: 0) + 1
        _messages.value = _messages.value.map {
            if (it.id == id) it.copy(reactions = updated) else it
        }
        bestEffort {
            transport.send(Reaction(id, emoji, senderId = localId, senderName = localName))
        }
    }

    private fun onReaction(reaction: Reaction) {
        if (reaction.messageId.isBlank() || reaction.emoji.isBlank() || reaction.emoji.length > 8) return
        _messages.value = _messages.value.map { message ->
            if (message.id == reaction.messageId) {
                val next = message.reactions.toMutableMap()
                next[reaction.emoji] = (next[reaction.emoji] ?: 0) + 1
                message.copy(reactions = next)
            } else {
                message
            }
        }
    }

    private fun onSystem(event: SystemEvent) {
        val actor = event.actorName?.takeIf { it.isNotBlank() } ?: "Участник"
        val text = when (event.kind) {
            "join" -> "$actor присоединился к комнате"
            "leave" -> "$actor покинул комнату"
            "play" -> "$actor запустил воспроизведение"
            "pause" -> "$actor поставил на паузу"
            else -> return
        }
        append(
            ChatMessage(
                id = newId(),
                text = text,
                sentAtMillis = clock(),
                isMine = false,
                status = MessageStatus.Sent,
                senderName = actor,
                isSystem = true,
            ),
        )
    }

    private fun onImageChunk(chunk: ChatImageChunk) {
        val slots = pendingImages[chunk.messageId] ?: return
        if (chunk.total != slots.size) return
        if (chunk.index !in slots.indices) return
        if (chunk.data.length > IMAGE_CHUNK_BYTES + 16) return

        slots[chunk.index] = chunk.data
        if (slots.all { it != null }) {
            val assembled = slots.joinToString(separator = "") { it.orEmpty() }
            if (assembled.length > MAX_IMAGE_BASE64) {
                pendingImages.remove(chunk.messageId)
                pendingTimeouts.remove(chunk.messageId)?.cancel()
                return
            }
            pendingImages.remove(chunk.messageId)
            pendingTimeouts.remove(chunk.messageId)?.cancel()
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
        val updated = (_messages.value + message)
            .sortedWith(compareBy({ it.sentAtMillis }, { it.id }))

        // Держим в памяти ограниченное окно, иначе долгая сессия съест RAM.
        _messages.value = if (updated.size > MAX_IN_MEMORY) {
            updated.takeLast(MAX_IN_MEMORY)
        } else {
            updated
        }
    }

    private fun updateStatus(id: String, status: MessageStatus) {
        _messages.value = _messages.value.map { message ->
            if (message.id == id) message.copy(status = status) else message
        }
    }

    /** Количество незавершённых сборок фото — для диагностики. */
    fun pendingImageCount(): Int = pendingImages.size

    /** Нарезка по байтам: кадр ограничен байтами, а не числом символов. */
    private fun splitByUtf8Bytes(value: String, maxBytes: Int): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var used = 0

        for (char in value) {
            val size = char.toString().toByteArray(Charsets.UTF_8).size
            if (used + size > maxBytes && current.isNotEmpty()) {
                parts += current.toString()
                current.setLength(0)
                used = 0
            }
            current.append(char)
            used += size
        }
        if (current.isNotEmpty()) parts += current.toString()
        return parts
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

    companion object {
        const val MAX_TEXT_CHARS = 4_096

        private const val MAX_WIRE_TEXT_CHARS = 8_192
        private const val MAX_ID_CHARS = 128
        private const val MAX_STORED = 200
        private const val MAX_IN_MEMORY = 1_000
        private const val IMAGE_TRANSFER_TIMEOUT_MS = 120_000L
        const val MAX_STORED_IMAGES = 10
        const val PERSIST_DEBOUNCE_MS = 3_000L
        const val IMAGE_CHUNK_BYTES = 40_000
        const val MAX_IMAGE_CHUNKS = 64
        const val MAX_PENDING_IMAGES = 8
        const val MAX_IMAGE_BASE64 = 2_000_000
        const val TYPING_SEND_INTERVAL_MS = 2_000L
        const val TYPING_STOP_MS = 3_000L
        const val TYPING_EXPIRE_MS = 4_000L
    }
}
