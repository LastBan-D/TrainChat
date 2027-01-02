package dev.trainchat.chat

import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.hasIncompleteImage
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Immutable room identity carried across every suspending inbound operation. */
internal data class ChatSessionSnapshot(val roomId: String?, val generation: Int)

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
    @Suppress("TooManyFunctions")
    internal interface Host {
        val messages: List<ChatMessage>

        fun captureSession(): ChatSessionSnapshot?

        fun isCurrentSession(session: ChatSessionSnapshot): Boolean

        /** Finds a record in the bounded window or in the paged store. */
        suspend fun findMessage(session: ChatSessionSnapshot, id: String): ChatMessage? = messages.firstOrNull { it.id == id }

        suspend fun wasDiscarded(session: ChatSessionSnapshot, id: String): Boolean? = false

        suspend fun append(session: ChatSessionSnapshot, message: ChatMessage): Boolean

        suspend fun appendIncoming(session: ChatSessionSnapshot, message: ChatMessage): Boolean {
            if (!append(session, message)) return false
            incrementUnread(session)
            return true
        }

        suspend fun updateStatus(session: ChatSessionSnapshot, id: String, status: MessageStatus): Boolean

        suspend fun editText(session: ChatSessionSnapshot, id: String, text: String): Boolean

        suspend fun addReaction(session: ChatSessionSnapshot, messageId: String, emoji: String, key: String): Boolean

        suspend fun removeMessage(session: ChatSessionSnapshot, id: String): Boolean

        fun setUnread(session: ChatSessionSnapshot, count: Int)

        fun incrementUnread(session: ChatSessionSnapshot)

        fun setPeerTyping(session: ChatSessionSnapshot, active: Boolean)

        suspend fun expireImage(session: ChatSessionSnapshot, id: String) = Unit

        suspend fun replaceImage(session: ChatSessionSnapshot, messageId: String, base64: String): Boolean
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
    private var receiveJob: Job? = null
    private var closed = false

    @Synchronized
    fun start(): Job {
        receiveJob?.takeIf { it.isActive }?.let { return it }
        if (closed) return Job().also(Job::cancel)
        return scope.launch(start = CoroutineStart.UNDISPATCHED) { receiveMessages() }.also { receiveJob = it }
    }

    @Suppress("TooGenericExceptionCaught") // Isolate arbitrary Exceptions per event; CancellationException and Error remain visible.
    private suspend fun receiveMessages() {
        try {
            transport.incomingEvents.collect { event ->
                val message = event.message
                try {
                    if (!isReady()) return@collect
                    val session = host.captureSession() ?: return@collect
                    if (event.roomId != null && event.roomId != session.roomId) return@collect
                    when (message) {
                        is ChatMessageWire -> onIncoming(session, message)
                        is ChatAck -> onAck(session, message)
                        is ChatImageChunk -> onImageChunk(session, message)
                        is Typing -> if (
                            (message.senderId?.length ?: 0) <= MAX_ID_CHARS &&
                            (message.senderName?.length ?: 0) <= dev.trainchat.proto.MAX_DEVICE_NAME_CHARS
                        ) {
                            onTyping(session, message.active)
                        }
                        is ChatEdit -> onEdit(session, message)
                        is ChatDelete -> onDelete(session, message.id, message.senderId, message.senderKey)
                        is Reaction -> onReaction(session, message)
                        is SystemEvent -> onSystem(session, message)
                        else -> Unit
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: IncomingHistoryUnavailable) {
                    forgetIncompleteImage(message)
                    // A failed lookup is not a missing ID. Do not overwrite or acknowledge it.
                } catch (failure: Exception) {
                    forgetIncompleteImage(message)
                    DiagnosticsLog.add("chat inbox: event failed (${failure.javaClass.simpleName})")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            DiagnosticsLog.add("chat inbox: incoming source failed (${failure.javaClass.simpleName})")
        }
    }

    private fun forgetIncompleteImage(message: dev.trainchat.proto.Message) {
        when (message) {
            is ChatMessageWire -> if (message.imageChunks != null) pendingImages.remove(message.id)
            is ChatImageChunk -> pendingImages.remove(message.messageId)
            else -> Unit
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

    /** Локальная реакция: ключ в том же формате, что у входящих («автор|сообщение|эмодзи»). */
    fun hasLocalReaction(messageId: String, emoji: String): Boolean = "$localId|$messageId|$emoji" in seenReactions

    fun rememberLocalReaction(messageId: String, emoji: String): Boolean = seenReactions.add("$localId|$messageId|$emoji")

    fun forgetLocalReaction(messageId: String, emoji: String) {
        seenReactions.remove("$localId|$messageId|$emoji")
    }

    @Synchronized
    fun close() {
        closed = true
        receiveJob?.cancel()
        receiveJob = null
        pendingImages.clear()
        typingExpireJob?.cancel()
    }

    fun assembling(id: String): Boolean = pendingImages.contains(id)

    fun pendingImageCount(): Int = pendingImages.size

    fun seenCount(): Int = seen.size()

    fun reactionCount(): Int = seenReactions.size()

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private suspend fun onIncoming(session: ChatSessionSnapshot, wire: ChatMessageWire) {
        if (wire.id.isBlank() || wire.id.length > MAX_ID_CHARS) return
        if (wire.text.length > MAX_WIRE_TEXT_CHARS) return
        if (wire.replyTo != null && (wire.replyTo.isBlank() || wire.replyTo.length > MAX_ID_CHARS)) return
        if ((wire.senderId?.length ?: 0) > MAX_ID_CHARS) return
        if (wire.senderName != null && wire.senderName.length > dev.trainchat.proto.MAX_DEVICE_NAME_CHARS) return
        if (wire.senderKey != null && wire.senderKey.length > MAX_SENDER_KEY_CHARS) return
        // A frame cannot be both a complete inline photo and a chunked header:
        // accepting both would leave an orphan assembler slot until timeout.
        if (wire.imageBase64 != null && wire.imageChunks != null) return
        if (wire.imageChunks != null && wire.imageChunks !in 1..MAX_IMAGE_CHUNKS) return
        val chunkCount = wire.imageChunks
        if (chunkCount != null && (wire.senderId.isNullOrBlank() || wire.senderKey.isNullOrBlank())) return
        if (wire.imageBase64 != null && !withContext(imageDispatcher) { imageValidator(wire.imageBase64) }) return
        if (!host.isCurrentSession(session)) return

        // Ищем всегда: id мог быть вытеснен из seen лимитом, а сообщение
        // всё ещё лежать в памяти — повтор не должен создать вторую строку.
        val existing = host.findMessage(session, wire.id)
        if (existing == null) {
            when (host.wasDiscarded(session, wire.id)) {
                true -> {
                    sendDeliveredAck(session, wire.id, wire.senderId)
                    return
                }
                null -> return
                false -> Unit
            }
        }
        val fresh = wire.id !in seen && existing == null

        // Повтор уже доставленного сообщения игнорируем. Исключение — фото,
        // которое не собралось: retry должен иметь право заново создать слоты.
        if (!fresh) {
            if (existing == null || existing.isMine) return
            // A retry is confirmed only for the matching durable record in the current room/session.
            if (wire.senderId.isNullOrBlank() || wire.senderId != existing.senderId) return
            if (wire.senderKey != existing.senderKey) return
            if (existing.text != wire.text || existing.replyTo != wire.replyTo) return
            if (chunkCount == null) {
                if (wire.imageBase64 != existing.imageBase64) return
                // Дублю отвечаем сохранённым статусом: если прочтение уже было
                // помечено, а его ack потерялся, retry собеседника восстановит Read.
                if (!wire.senderKey.isNullOrBlank()) receivedThisSession.add(wire.id)
                sendAck(
                    session,
                    wire.id,
                    existing.senderId,
                    read = existing.status == MessageStatus.Read && !existing.hasIncompleteImage,
                )
                return
            }
            if (existing.imageBase64 != null) {
                if (!wire.senderKey.isNullOrBlank()) receivedThisSession.add(wire.id)
                sendAck(
                    session,
                    wire.id,
                    existing.senderId,
                    read = existing.status == MessageStatus.Read && !existing.hasIncompleteImage,
                )
                return
            }
            // The photo header was stored before the chunks finished; continue reassembly below.
        }

        // Reserve capacity before writing a header so every accepted row has a timeout.
        if (chunkCount != null) {
            val accepted = pendingImages.begin(
                wire.id,
                chunkCount,
                wire.senderId,
                wire.senderKey,
                allowRechunk = existing?.hasIncompleteImage == true,
            ) {
                host.expireImage(session, wire.id)
            }
            if (!accepted) return
        }

        if (fresh) {
            val message = ChatMessage(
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
                imagePending = chunkCount != null && wire.imageBase64 == null,
            )
            // Принимаем и подтверждаем только после устойчивой записи.
            if (!host.appendIncoming(session, message)) {
                if (chunkCount != null) pendingImages.remove(wire.id)
                return
            }
            seen.add(wire.id)
            if (wire.senderId != localId) receivedThisSession.add(wire.id)
            if (chunkCount == null) sendDeliveredAck(session, wire.id, wire.senderId)
        }
    }

    @Suppress("ReturnCount")
    private suspend fun onAck(session: ChatSessionSnapshot, ack: ChatAck) {
        if (ack.id.isBlank() || ack.id.length > MAX_ID_CHARS) return
        if (ack.senderId.isNullOrBlank()) return
        // Read receipt принимается только адресатом: ack должен быть прямо
        // адресован этому устройству (автору подтверждаемого сообщения).
        if (ack.to != localId) return
        // Подтверждать можно только собственные сообщения: иначе участник
        // помечает прочитанными чужие и сбивает статусы у всех.
        val message = host.findMessage(session, ack.id) ?: return
        if (!message.isMine) return
        // Статус не понижается: поздний delivered-ack не откатывает Read.
        val next = if (ack.read) MessageStatus.Read else MessageStatus.Delivered
        if (message.status == MessageStatus.Read && next != MessageStatus.Read) return
        if (message.status == MessageStatus.Failed) return
        host.updateStatus(session, ack.id, next)
    }

    private fun onTyping(session: ChatSessionSnapshot, active: Boolean) {
        host.setPeerTyping(session, active)
        typingExpireJob?.cancel()
        if (active) {
            typingExpireJob = scope.launch {
                delay(TYPING_EXPIRE_MS)
                host.setPeerTyping(session, false)
            }
        }
    }

    @Suppress("ReturnCount")
    private suspend fun onEdit(session: ChatSessionSnapshot, edit: ChatEdit) {
        if (edit.id.isBlank() || edit.id.length > MAX_ID_CHARS) return
        if (edit.text.isBlank() || edit.text.length > MAX_WIRE_TEXT_CHARS) return
        if (edit.senderId != null && edit.senderId.length > MAX_ID_CHARS) return
        val message = host.findMessage(session, edit.id) ?: return
        if (message.isMine || message.isSystem) return
        // Правку подтверждает только автор: legacy-сообщения без senderId
        // из сети не редактируются, иначе любой участник переписал бы их всем.
        if (message.senderId.isNullOrBlank() || edit.senderId != message.senderId) return
        // Авторство подтверждается всегда ключом подписи. Legacy-записи без
        // сохранённого senderKey нельзя безопасно связать с отправителем:
        // подделав deviceId, любой одобренный гость переписал бы чужую историю.
        if (message.senderKey.isNullOrBlank() || edit.senderKey != message.senderKey) return
        host.editText(session, edit.id, edit.text)
    }

    private suspend fun onDelete(session: ChatSessionSnapshot, id: String, senderId: String?, senderKey: String? = null) {
        if (id.isBlank() || id.length > MAX_ID_CHARS) return
        if (senderId != null && senderId.length > MAX_ID_CHARS) return
        val message = host.findMessage(session, id) ?: return
        // Служебные сообщения («X присоединился») созданы без senderId:
        // иначе любой участник мог бы удалить или переписать их всем.
        if (message.isMine || message.isSystem) return
        // Удаление подтверждает только автор; keyless legacy-записи из сети не удаляем.
        if (message.senderId.isNullOrBlank() || senderId != message.senderId) return
        if (message.senderKey.isNullOrBlank() || senderKey != message.senderKey) return
        host.removeMessage(session, id)
    }

    @Suppress("ReturnCount")
    private suspend fun onReaction(session: ChatSessionSnapshot, reaction: Reaction) {
        if (reaction.messageId.isBlank() || reaction.messageId.length > MAX_ID_CHARS) return
        if (reaction.emoji.isBlank() || reaction.emoji.length > 8) return
        if (reaction.senderName != null && reaction.senderName.length > dev.trainchat.proto.MAX_DEVICE_NAME_CHARS) return
        // Длина senderId ограничивается до построения ключа: иначе длинный id
        // из сети съедает бюджет seenReactions и приводит к OOM.
        val senderId = reaction.senderId.orEmpty()
        if (senderId.length > MAX_ID_CHARS) return
        // Сначала ищем сообщение: реакция на неизвестный id не должна занимать
        // слот дедуп-множества, иначе флуд несуществующими id снова растит память.
        val message = host.findMessage(session, reaction.messageId) ?: return
        // Один участник — один голос: иначе повтор той же реакции бесконечно
        // накручивает счётчик.
        val key = "$senderId|${reaction.messageId}|${reaction.emoji}"
        if (key in seenReactions || key in message.reactionKeys) return
        // Ограничение хранимых реакций защищает запись от неограниченного роста:
        // каждая новая реакция переписывает весь зашифрованный чанк.
        if (message.reactionKeys.size >= ChatRepository.MAX_REACTION_KEYS ||
            message.reactions.size >= ChatRepository.MAX_REACTION_KEYS
        ) {
            return
        }
        if (host.addReaction(session, reaction.messageId, reaction.emoji, key)) {
            seenReactions.add(key)
        }
    }

    private suspend fun onSystem(session: ChatSessionSnapshot, event: SystemEvent) {
        val actor = event.actorName
            ?.takeIf { it.length <= dev.trainchat.proto.MAX_DEVICE_NAME_CHARS }
            ?.sanitizePeerName()
            ?.takeIf { it.isNotBlank() }
        val text = systemText(event.kind, actor)
        if (text.isEmpty()) return
        host.append(
            session,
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

    private suspend fun onImageChunk(session: ChatSessionSnapshot, chunk: ChatImageChunk) {
        if (chunk.messageId.isBlank() || chunk.messageId.length > MAX_ID_CHARS) return
        val message = host.findMessage(session, chunk.messageId) ?: return
        // Последняя линия защиты: фото прикрепляется только к сообщению
        // того же автора и ключа, и только если фото ещё не собрано.
        if (message.imageBase64 != null || !pendingImages.contains(chunk.messageId)) return
        if (chunk.senderId.isNullOrBlank() || chunk.senderId != message.senderId) return
        if (chunk.senderKey.isNullOrBlank() || chunk.senderKey != message.senderKey) return
        val assembled = pendingImages.add(chunk)
        if (assembled == null) {
            if (!pendingImages.contains(chunk.messageId)) host.expireImage(session, chunk.messageId)
            return
        }
        if (host.replaceImage(session, chunk.messageId, assembled)) {
            // Пока фото не было собрано, пользователь видел только заголовок:
            // Read допустим лишь для уже полной записи, а не для собранной сейчас.
            val wasIncomplete = message.hasIncompleteImage
            sendAck(
                session,
                chunk.messageId,
                message.senderId,
                read = message.status == MessageStatus.Read && !wasIncomplete,
            )
        } else {
            host.expireImage(session, chunk.messageId)
        }
    }

    private suspend fun sendDeliveredAck(session: ChatSessionSnapshot, id: String, authorId: String?) {
        sendAck(session, id, authorId, read = false)
    }

    private suspend fun sendAck(session: ChatSessionSnapshot, id: String, authorId: String?, read: Boolean) {
        if (!host.isCurrentSession(session) || authorId.isNullOrBlank()) return
        bestEffort {
            transport.send(
                signAck(ChatAck(id = id, read = read, senderId = localId, to = authorId)),
            )
        }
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

internal class IncomingHistoryUnavailable : Exception()
