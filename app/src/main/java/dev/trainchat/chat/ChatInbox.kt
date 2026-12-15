package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.SystemEventKind
import dev.trainchat.proto.Typing
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Приём входящих кадров чата: дедупликация, подтверждения, фото, правки,
 * удаления, реакции и служебные события.
 *
 * Памятью сообщений владеет [ChatRepository]; всё, что нужно менять в ней,
 * идёт через [Host]. Собственный id не считается «чужим»: авторство
 * подтверждается локальным созданием сообщения, а не полем из сети.
 */
internal class ChatInbox(
    private val scope: CoroutineScope,
    private val transport: RoomTransport,
    private val clock: () -> Long,
    private val newId: () -> String,
    private val localId: String,
    maxTrackedIds: Int,
    private val imageDispatcher: CoroutineDispatcher,
    private val imageValidator: (String) -> Boolean,
    private val isReady: () -> Boolean,
    private val host: Host,
    private val signAck: suspend (ChatAck) -> ChatAck = { it },
    private val systemText: (SystemEventKind, String?) -> String = ::defaultSystemText,
) {
    internal interface Host {
        val messages: List<ChatMessage>

        fun append(message: ChatMessage)

        fun updateStatus(id: String, status: MessageStatus)

        fun editText(id: String, text: String)

        fun addReaction(messageId: String, emoji: String)

        fun removeMessage(id: String)

        fun setUnread(count: Int)

        fun incrementUnread()

        fun setPeerTyping(active: Boolean)

        fun replaceImage(messageId: String, base64: String)
    }

    private val seen = BoundedDedupSet(maxTrackedIds)
    private val seenReactions = BoundedDedupSet(maxTrackedIds)

    /**
     * id входящих, реально полученных в этой сессии: только их подтверждаем прочитанными.
     * При вытеснении за лимит ack для старых id не отправляется — статус у
     * собеседника останется Delivered; на лимит памяти это не влияет.
     */
    private val receivedThisSession = BoundedDedupSet(maxTrackedIds)
    private val pendingImages = ImageChunkAssembler(scope, imageDispatcher, imageValidator)
    private var typingExpireJob: Job? = null

    fun start(): Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { receiveMessages() }

    private suspend fun receiveMessages() {
        transport.incoming.collect { message ->
            if (!isReady()) return@collect
            when (message) {
                is ChatMessageWire -> onIncoming(message)
                is ChatAck -> onAck(message)
                is ChatImageChunk -> onImageChunk(message)
                is Typing -> if (
                    (message.senderId?.length ?: 0) <= MAX_ID_CHARS &&
                    (message.senderName?.length ?: 0) <= dev.trainchat.proto.MAX_DEVICE_NAME_CHARS
                ) {
                    onTyping(message.active)
                }
                is ChatEdit -> onEdit(message)
                is ChatDelete -> onDelete(message.id, message.senderId)
                is Reaction -> onReaction(message)
                is SystemEvent -> onSystem(message)
                else -> Unit
            }
        }
    }

    /** Своё сообщение тоже занимает слот дедупа: эхо из сети не создаст дубль. */
    fun rememberOwn(id: String) {
        seen.add(id)
    }

    fun rememberAll(ids: Collection<String>) {
        seen.addAll(ids)
    }

    fun wasReceived(id: String): Boolean = id in receivedThisSession

    /** Сброс сессии: смена комнаты и «Очистить историю». */
    fun clearSession() {
        seen.clear()
        seenReactions.clear()
        receivedThisSession.clear()
        pendingImages.clear()
        typingExpireJob?.cancel()
    }

    fun removePendingImage(id: String) {
        pendingImages.remove(id)
    }

    fun close() {
        typingExpireJob?.cancel()
    }

    fun pendingImageCount(): Int = pendingImages.size

    fun seenCount(): Int = seen.size()

    fun reactionCount(): Int = seenReactions.size()

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private suspend fun onIncoming(wire: ChatMessageWire) {
        if (wire.id.isBlank() || wire.id.length > MAX_ID_CHARS) return
        if (wire.text.length > MAX_WIRE_TEXT_CHARS) return
        if (wire.replyTo != null && (wire.replyTo.isBlank() || wire.replyTo.length > MAX_ID_CHARS)) return
        if ((wire.senderId?.length ?: 0) > MAX_ID_CHARS) return
        if (wire.senderName != null && wire.senderName.length > dev.trainchat.proto.MAX_DEVICE_NAME_CHARS) return
        if (wire.senderKey != null && wire.senderKey.length > MAX_SENDER_KEY_CHARS) return
        if (wire.imageBase64 != null && !withContext(imageDispatcher) { imageValidator(wire.imageBase64) }) return

        val isNew = seen.add(wire.id)
        // Ищем всегда: id мог быть вытеснен из seen лимитом, а сообщение
        // всё ещё лежать в памяти — повтор не должен создать вторую строку.
        val existing = host.messages.firstOrNull { it.id == wire.id }
        val fresh = isNew && existing == null

        // Повтор уже доставленного сообщения игнорируем. Исключение — фото,
        // которое не собралось: retry должен иметь право заново создать слоты.
        if (!fresh) {
            if (existing == null || existing.imageBase64 != null) return
            // Чужой заголовок с тем же id (другой senderId или ключ) не может
            // перезапустить сборку pending-фото и прикрепить своё изображение.
            if (wire.senderId.isNullOrBlank() || wire.senderId != existing.senderId) return
            if (wire.senderKey != existing.senderKey) return
        }

        val chunkCount = wire.imageChunks?.takeIf { it in 1..MAX_IMAGE_CHUNKS }

        if (fresh) {
            if (wire.senderId != localId) receivedThisSession.add(wire.id)
            host.append(
                ChatMessage(
                    id = wire.id,
                    text = wire.text,
                    sentAtMillis = safePeerTimestamp(wire.sentAtMillis),
                    // E: «моё» определяется тем, что сообщение создано
                    // локально, а не полем senderId из сети. Иначе гость
                    // мог подставить чужой id и выдать себя за собеседника.
                    isMine = false,
                    status = MessageStatus.Delivered,
                    replyTo = wire.replyTo,
                    imageBase64 = wire.imageBase64,
                    senderId = wire.senderId,
                    senderName = wire.senderName?.sanitizePeerName(),
                    senderKey = wire.senderKey,
                ),
            )
            host.incrementUnread()
            bestEffort {
                transport.send(
                    signAck(
                        ChatAck(
                            id = wire.id,
                            read = false,
                            senderId = localId,
                            to = wire.senderId,
                        ),
                    ),
                )
            }
        } else if (chunkCount == null) {
            // Уже известное сообщение без валидного описания фото не чиним.
            return
        }

        if (chunkCount != null && (isNew || existing?.imageBase64 == null)) {
            if (wire.senderId.isNullOrBlank() || wire.senderKey.isNullOrBlank()) return
            pendingImages.begin(wire.id, chunkCount, wire.senderId, wire.senderKey)
        }
    }

    @Suppress("ReturnCount")
    private fun onAck(ack: ChatAck) {
        if (ack.id.isBlank() || ack.id.length > MAX_ID_CHARS) return
        if (ack.senderId.isNullOrBlank()) return
        // Read receipt принимается только адресатом: ack должен быть прямо
        // адресован этому устройству (автору подтверждаемого сообщения).
        if (ack.to != localId) return
        // Подтверждать можно только собственные сообщения: иначе участник
        // помечает прочитанными чужие и сбивает статусы у всех.
        val message = host.messages.firstOrNull { it.id == ack.id } ?: return
        if (!message.isMine) return
        // Статус не понижается: поздний delivered-ack не откатывает Read.
        val next = if (ack.read) MessageStatus.Read else MessageStatus.Delivered
        if (message.status == MessageStatus.Read && next != MessageStatus.Read) return
        if (message.status == MessageStatus.Failed) return
        host.updateStatus(ack.id, next)
    }

    private fun onTyping(active: Boolean) {
        host.setPeerTyping(active)
        typingExpireJob?.cancel()
        if (active) {
            typingExpireJob = scope.launch {
                delay(TYPING_EXPIRE_MS)
                host.setPeerTyping(false)
            }
        }
    }

    private fun onEdit(edit: ChatEdit) {
        if (edit.id.isBlank() || edit.id.length > MAX_ID_CHARS) return
        if (edit.text.isBlank() || edit.text.length > MAX_WIRE_TEXT_CHARS) return
        if (edit.senderId != null && edit.senderId.length > MAX_ID_CHARS) return
        val message = host.messages.firstOrNull { it.id == edit.id } ?: return
        if (message.isMine || message.isSystem) return
        // Правку подтверждает только автор: legacy-сообщения без senderId
        // из сети не редактируются, иначе любой участник переписал бы их всем.
        if (message.senderId.isNullOrBlank() || edit.senderId != message.senderId) return
        host.editText(edit.id, edit.text)
    }

    private fun onDelete(id: String, senderId: String?) {
        if (id.isBlank() || id.length > MAX_ID_CHARS) return
        if (senderId != null && senderId.length > MAX_ID_CHARS) return
        val message = host.messages.firstOrNull { it.id == id } ?: return
        // Служебные сообщения («X присоединился») созданы без senderId:
        // иначе любой участник мог бы удалить или переписать их всем.
        if (message.isMine || message.isSystem) return
        // Удаление подтверждает только автор; без автора из сети — не удаляем.
        if (message.senderId.isNullOrBlank() || senderId != message.senderId) return
        host.removeMessage(id)
    }

    private fun onReaction(reaction: Reaction) {
        if (reaction.messageId.isBlank() || reaction.messageId.length > MAX_ID_CHARS) return
        if (reaction.emoji.isBlank() || reaction.emoji.length > 8) return
        if (reaction.senderName != null && reaction.senderName.length > dev.trainchat.proto.MAX_DEVICE_NAME_CHARS) return
        // Длина senderId ограничивается до построения ключа: иначе длинный id
        // из сети съедает бюджет seenReactions и приводит к OOM.
        val senderId = reaction.senderId.orEmpty()
        if (senderId.length > MAX_ID_CHARS) return
        // Сначала ищем сообщение: реакция на неизвестный id не должна занимать
        // слот дедуп-множества, иначе флуд несуществующими id снова растит память.
        val message = host.messages.firstOrNull { it.id == reaction.messageId } ?: return
        // Один участник — один голос: иначе повтор той же реакции бесконечно
        // накручивает счётчик.
        val key = "$senderId|${reaction.messageId}|${reaction.emoji}"
        if (!seenReactions.add(key)) return
        host.addReaction(reaction.messageId, reaction.emoji)
    }

    private fun onSystem(event: SystemEvent) {
        val actor = event.actorName
            ?.takeIf { it.length <= dev.trainchat.proto.MAX_DEVICE_NAME_CHARS }
            ?.sanitizePeerName()
            ?.takeIf { it.isNotBlank() }
        val text = systemText(event.kind, actor)
        if (text.isEmpty()) return
        host.append(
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

    private suspend fun onImageChunk(chunk: ChatImageChunk) {
        val message = host.messages.firstOrNull { it.id == chunk.messageId } ?: return
        // Последняя линия защиты: фото прикрепляется только к сообщению
        // того же автора и ключа, и только если фото ещё не собрано.
        if (message.imageBase64 != null) return
        if (chunk.senderId.isNullOrBlank() || chunk.senderId != message.senderId) return
        if (chunk.senderKey.isNullOrBlank() || chunk.senderKey != message.senderKey) return
        val assembled = pendingImages.add(chunk) ?: return
        host.replaceImage(chunk.messageId, assembled)
    }

    private fun safePeerTimestamp(timestamp: Long): Long {
        val now = clock()
        val oldestAllowed = (now - MAX_PAST_TIMESTAMP_SKEW_MS).coerceAtLeast(0L)
        return if (
            timestamp < oldestAllowed ||
            timestamp > now + MAX_FUTURE_TIMESTAMP_SKEW_MS
        ) {
            now
        } else {
            timestamp
        }
    }

    companion object {
        /** Нейтральный fallback для JVM-тестов; продовые строки приходят из ресурсов. */
        internal fun defaultSystemText(kind: SystemEventKind, actor: String?): String {
            val name = actor ?: "Participant"
            return when (kind) {
                SystemEventKind.Join -> "$name joined the room"
                SystemEventKind.Leave -> "$name left the room"
                SystemEventKind.Play -> "$name started playback"
                SystemEventKind.Pause -> "$name paused playback"
                else -> ""
            }
        }

        private const val MAX_WIRE_TEXT_CHARS = ChatRepository.MAX_TEXT_CHARS
        const val MAX_ID_CHARS = 128
        const val MAX_IMAGE_CHUNKS = 64
        const val MAX_SENDER_KEY_CHARS = 256
        const val TYPING_EXPIRE_MS = 4_000L
        const val MAX_FUTURE_TIMESTAMP_SKEW_MS = 5 * 60 * 1_000L
        const val MAX_PAST_TIMESTAMP_SKEW_MS = 10L * 365 * 24 * 60 * 60 * 1_000
    }
}

private fun String.sanitizePeerName(): String = filterNot { Character.isISOControl(it) }
    .trim()
    .take(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS)
