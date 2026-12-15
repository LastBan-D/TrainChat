package dev.trainchat.chat

import androidx.annotation.VisibleForTesting
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.util.bestEffort
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HistoryIssue { Read, Save, Clear, Switch }

private class StaleChatSessionException : IllegalStateException("Комната чата уже изменилась")

/** Переписка, статусы доставки и сохранение истории текущей комнаты. */
class ChatRepository(
    private val transport: RoomTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    store: MessageStore? = null,
    private val localId: String = "local",
    private val localName: String = "Я",
    /** Ключ подписи установки: авторство подтверждается им, а не id из сети. */
    private val identity: DeviceIdentity = SoftwareDeviceIdentity,
    /**
     * A7: если комната меняется, когда связь уже установлена, историю надо
     * прочитать сразу — второй коллектор в AppGraph может не прислать
     * повторный `Connected`. В тестах по умолчанию связи нет.
     */
    isConnected: () -> Boolean = { false },
    /**
     * Пауза перед записью истории на диск. В тестах уменьшается, чтобы не
     * ждать реальные 3 с на каждый прогон (см. PERSIST_DEBOUNCE_MS).
     */
    persistDebounceMs: Long = PERSIST_DEBOUNCE_MS,
    /**
     * Диспетчер для тяжёлых операций с фото (нарезка/склейка base64).
     * По умолчанию `Dispatchers.Default`, в тестах — тестовый, чтобы
     * `runCurrent()` видел результат без гонки по реальному времени.
     */
    private val imageDispatcher: CoroutineDispatcher = Dispatchers.Default,
    /**
     * Лимит дедуп-множеств (см. [MAX_TRACKED_IDS]). В тестах уменьшается,
     * чтобы проверить вытеснение без гонки десятков тысяч сообщений.
     */
    private val maxTrackedIds: Int = MAX_TRACKED_IDS,
    private val imageValidator: (String) -> Boolean = ::isSafeChatImage,
    private val expectedRoom: (() -> String?)? = null,
    storageDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ChatNotificationState {
    init {
        require(maxTrackedIds > 0) { "maxTrackedIds должен быть положительным" }
        require(localId.isNotBlank() && localId.length <= 128) { "localId должен быть длиной 1–128 символов" }
    }

    private val safeLocalName = localName.filterNot { Character.isISOControl(it) }
        .trim()
        .take(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS)

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    override val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    val historyIssue: StateFlow<HistoryIssue?> get() = history.issue

    private val _unread = MutableStateFlow(0)
    override val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _peerTyping = MutableStateFlow(false)
    val peerTyping: StateFlow<Boolean> = _peerTyping.asStateFlow()

    private var job: Job? = null
    private var typingStopJob: Job? = null
    private var lastTypingSentAt = -10_000L

    /**
     * Владелец истории комнаты: диск, мьютекс, поколения и активация.
     * Сообщения, бейджи и дедуп остаются в репозитории, поэтому состояние
     * передаётся через [HistoryPersistence.Host].
     */
    private val history = HistoryPersistence(
        store = store,
        scope = scope,
        messages = _messages,
        storageDispatcher = storageDispatcher,
        isConnected = isConnected,
        expectedRoom = expectedRoom,
        persistDebounceMs = persistDebounceMs,
        host = object : HistoryPersistence.Host {
            override fun onRoomSwitched(room: String) {
                // Подписи привязаны к комнате: транспорт проверяет их тем же id.
                transport.setRoomId(room)
                lastTypingSentAt = -10_000L
                _messages.value = emptyList()
                _unread.value = 0
                _peerTyping.value = false
                inbox.clearSession()
                typingStopJob?.cancel()
            }

            override fun onHistoryLoaded(loaded: List<ChatMessage>): List<ChatMessage> {
                // Сообщения, пришедшие за время загрузки, не теряем.
                // update(), а не чтение + присваивание: send() может добавить
                // сообщение между этими шагами на другом потоке, и простое
                // присваивание затёрло бы его пустым снапшотом.
                var all: List<ChatMessage> = emptyList()
                _messages.update { current ->
                    all = capImageMemory(
                        (loaded + current)
                            .associateBy { it.id }
                            .values
                            .toList()
                            .takeLast(MAX_IN_MEMORY),
                    )
                    all
                }
                inbox.rememberAll(all.map { it.id })
                _unread.value = all.count {
                    !it.isMine && !it.isSystem && it.status != MessageStatus.Read
                }
                return all
            }

            override fun onLoadError(room: String) {
                DiagnosticsLog.add(
                    "история: файл комнаты $room не прочитан — запись отключена до «Очистить историю»",
                )
            }

            override fun onHistoryCleared() {
                lastTypingSentAt = -10_000L
                _messages.value = emptyList()
                _unread.value = 0
                _peerTyping.value = false
                inbox.clearSession()
                typingStopJob?.cancel()
            }

            override fun clearMessagesIf(snapshot: List<ChatMessage>): Boolean = _messages.compareAndSet(snapshot, emptyList())
        },
    )

    /**
     * Приём входящих кадров: дедуп, подтверждения, фото и служебные события.
     * Память сообщений остаётся здесь — обмен идёт через [ChatInbox.Host].
     */
    private val inbox = ChatInbox(
        scope = scope,
        transport = transport,
        clock = clock,
        newId = newId,
        localId = localId,
        maxTrackedIds = maxTrackedIds,
        imageDispatcher = imageDispatcher,
        imageValidator = imageValidator,
        isReady = { isChatReady() },
        signAck = { signing.sign(it) },
        host = object : ChatInbox.Host {
            override val messages: List<ChatMessage> get() = _messages.value

            override fun append(message: ChatMessage) {
                this@ChatRepository.append(message)
            }

            override fun updateStatus(id: String, status: MessageStatus) {
                this@ChatRepository.updateStatus(id, status)
            }

            override fun editText(id: String, text: String) {
                _messages.value = _messages.value.map {
                    if (it.id == id) it.copy(text = text) else it
                }
            }

            override fun addReaction(messageId: String, emoji: String) {
                val message = _messages.value.firstOrNull { it.id == messageId } ?: return
                val next = message.reactions.toMutableMap()
                next[emoji] = (next[emoji] ?: 0) + 1
                _messages.value = _messages.value.map {
                    if (it.id == messageId) it.copy(reactions = next) else it
                }
            }

            override fun removeMessage(id: String) {
                this@ChatRepository.removeMessage(id)
            }

            override fun setUnread(count: Int) {
                _unread.value = count
            }

            override fun incrementUnread() {
                _unread.value += 1
            }

            override fun setPeerTyping(active: Boolean) {
                _peerTyping.value = active
            }

            override fun replaceImage(messageId: String, base64: String) {
                _messages.update { messages ->
                    capImageMemory(
                        messages.map { message ->
                            if (message.id == messageId) message.copy(imageBase64 = base64) else message
                        },
                    )
                }
            }
        },
    )

    /** Текущая комната истории; null — комната ещё не выбрана. */
    val historyRoom: StateFlow<String?> get() = history.room
    private val roomId: String? get() = history.room.value
    private val historyGeneration: Int get() = history.generation
    private val signingDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.IO
    private val signing = ChatMessageSigning(identity, signingDispatcher) { roomId.orEmpty() }

    private data class ChatSessionSnapshot(val roomId: String?, val generation: Int)

    private fun captureSession(): ChatSessionSnapshot? = ChatSessionSnapshot(roomId, historyGeneration).takeIf { isChatReady(it.roomId) }

    private fun isCurrentSession(session: ChatSessionSnapshot): Boolean = session.generation == historyGeneration &&
        session.roomId == roomId &&
        isChatReady(session.roomId)

    fun start() {
        if (job != null) return
        history.start()
        job = inbox.start()
    }

    /**
     * Переключение истории на комнату [newRoomId].
     *
     * Для той же комнаты (переподключение) ничего не делает. Для другой —
     * сохраняет историю старой комнаты **полностью** (debounce 3 с мог не
     * успеть), очищает сообщения и непрочитанные и ждёт установки связи.
     * Сам файл новой комнаты не трогается до [activateRoom]: чужой QR или
     * неудачный join не должны затирать историю предыдущей комнаты.
     *
     * Запись идёт в IO без блокировки Main. Если во время сохранения пришло
     * новое сообщение, оно тоже попадёт в файл: цикл повторяется, пока
     * память не стабилизируется, и только потом очищается.
     */
    suspend fun switchRoom(newRoomId: String) {
        history.switchRoom(newRoomId)
    }

    fun isChatReady(
        room: String? = history.room.value,
        issue: HistoryIssue? = history.issue.value,
    ): Boolean {
        val expected = expectedRoom
        if (room == null && expected != null) return false
        return issue != HistoryIssue.Switch && (expected == null || expected() == room)
    }

    /**
     * Комната установила соединение — теперь можно прочитать её историю.
     * Вызывается из AppGraph при `ConnectionStatus.Connected`.
     */
    fun activateRoom() {
        history.activateRoom()
    }

    /** @return отправленное сообщение с итоговым статусом либо null для пустой/слишком длинной строки. */
    suspend fun send(text: String, replyTo: String? = null): ChatMessage? {
        val session = captureSession() ?: return null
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
            senderName = safeLocalName,
        )
        append(message)

        return try {
            ensureCurrentSession(session)
            transport.send(
                signing.sign(
                    ChatMessageWire(
                        id = message.id,
                        text = message.text,
                        sentAtMillis = message.sentAtMillis,
                        replyTo = replyTo,
                        senderId = localId,
                        senderName = safeLocalName,
                    ),
                    forRoom = session.roomId.orEmpty(),
                ),
            )
            ensureCurrentSession(session)
            updateStatus(message.id, MessageStatus.Sent)
            message.copy(status = MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            // Отмена (таймаут быстрого ответа/уход из приложения) не должна
            // оставлять вечный статус «отправляется»: разрешаем retry.
            updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
            throw cancelled
        } catch (_: Throwable) {
            updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Отправка фотографии: большая картинка режется на части по лимиту кадра. */
    suspend fun sendImage(
        base64: String,
        caption: String = "",
        replyTo: String? = null,
    ): ChatMessage? {
        val session = captureSession() ?: return null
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
            senderName = safeLocalName,
        )
        append(message)

        return try {
            if (!withContext(imageDispatcher) { imageValidator(base64) }) {
                updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
                return message.copy(status = MessageStatus.Failed)
            }
            // Тяжёлая нарезка и подпись чанков (Keystore — IPC) уходят с
            // главного потока: 2 МБ текста на Main — jank. Внутри try:
            // отмена на этой точке не должна оставлять сообщение в `Sending`.
            val chunks = withContext(imageDispatcher) {
                val parts = splitByUtf8Bytes(base64, IMAGE_CHUNK_BYTES)
                parts.mapIndexed { index, part ->
                    signing.sign(
                        ChatImageChunk(
                            messageId = message.id,
                            index = index,
                            total = parts.size,
                            data = part,
                            senderId = localId,
                        ),
                        forRoom = session.roomId.orEmpty(),
                    )
                }
            }

            if (!isCurrentSession(session)) {
                updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
                return message.copy(status = MessageStatus.Failed)
            }
            transport.send(
                signing.sign(
                    ChatMessageWire(
                        id = message.id,
                        text = text,
                        sentAtMillis = message.sentAtMillis,
                        replyTo = replyTo,
                        imageChunks = chunks.size,
                        senderId = localId,
                        senderName = safeLocalName,
                    ),
                    forRoom = session.roomId.orEmpty(),
                ),
            )
            chunks.forEach { chunk ->
                if (!isCurrentSession(session)) {
                    updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
                    return message.copy(status = MessageStatus.Failed)
                }
                transport.send(chunk)
            }
            ensureCurrentSession(session)
            updateStatus(message.id, MessageStatus.Sent)
            message.copy(status = MessageStatus.Sent)
        } catch (cancelled: CancellationException) {
            updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
            throw cancelled
        } catch (error: Throwable) {
            updateStatusIfCurrent(session, message.id, MessageStatus.Failed)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Открыли чат: сбрасываем бейдж и подтверждаем прочтение собеседнику. */
    suspend fun markRead() {
        if (!isChatReady()) return
        _unread.value = 0
        // Фиксируем и сообщения, и id для подтверждения до отправки:
        // switchRoom во время цикла не должен отправить ack другому собеседнику.
        val toAck = _messages.value
            .filter { !it.isMine && !it.isSystem && it.status != MessageStatus.Read }
        val ackTargets = toAck
            .filter { inbox.wasReceived(it.id) }
            .mapNotNull { message -> message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it } }
        val room = roomId
        toAck.forEach { message -> updateStatus(message.id, MessageStatus.Read) }
        // Прочитанное из истории (не полученное в этой сессии) помечаем
        // локально, но собеседнику не подтверждаем: за его часами мы не
        // следим, а в новой комнате это вообще другое устройство.
        ackTargets.forEach { (id, author) ->
            if (roomId == room) {
                bestEffort {
                    transport.send(
                        signing.sign(
                            ChatAck(id = id, read = true, senderId = localId, to = author),
                        ),
                    )
                }
            }
        }
    }

    fun close() {
        // B: сначала фиксируем последние сообщения, потом отменяем задачи.
        history.close()
        job?.cancel()
        typingStopJob?.cancel()
        inbox.close()
        job = null
    }

    /**
     * B: немедленно сбросить историю на диск, не дожидаясь debounce.
     * Вызывается при уходе в фон (ON_STOP/onPause) и в [close].
     */
    fun requestFlush() {
        history.requestFlush()
    }

    /**
     * Дождаться финальной записи. Не дублирует [requestFlush]: тот лишь
     * планирует запись без блокировки, а этот нужен тестам debounce и явным
     * сценариям выхода, где важно дождаться результата на диске.
     */
    suspend fun flushNow() {
        history.flushNow()
    }

    /** Полная очистка истории (файл на диске тоже). */
    fun clear() {
        history.clear()
    }

    suspend fun retryClear() {
        history.retryClear()
    }

    /** Вызывать на каждый ввод: не чаще раза в 2 с уходит «печатает». */
    fun notifyTyping() {
        if (!isChatReady()) return
        val now = clock()
        if (now - lastTypingSentAt >= TYPING_SEND_INTERVAL_MS) {
            lastTypingSentAt = now
            val generation = historyGeneration
            scope.launch {
                if (generation != historyGeneration || !isChatReady()) return@launch
                bestEffort {
                    transport.send(Typing(active = true, senderId = localId, senderName = safeLocalName))
                }
            }
        }

        typingStopJob?.cancel()
        typingStopJob = scope.launch {
            delay(TYPING_STOP_MS)
            bestEffort {
                transport.send(Typing(active = false, senderId = localId, senderName = safeLocalName))
            }
        }
    }

    /** Редактирование своего текстового сообщения. */
    suspend fun edit(id: String, newText: String): Boolean {
        val session = captureSession() ?: return false
        val trimmed = newText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_TEXT_CHARS) return false

        val message = _messages.value.firstOrNull { it.id == id } ?: return false
        if (!message.isMine || message.imageBase64 != null) return false

        _messages.value = _messages.value.map {
            if (it.id == id) it.copy(text = trimmed) else it
        }
        return try {
            ensureCurrentSession(session)
            transport.send(
                signing.sign(ChatEdit(id = id, text = trimmed, senderId = localId), forRoom = session.roomId.orEmpty()),
            )
            ensureCurrentSession(session)
            true
        } catch (cancelled: CancellationException) {
            restoreEditedMessage(session, id, trimmed, message.text)
            throw cancelled
        } catch (_: Throwable) {
            restoreEditedMessage(session, id, trimmed, message.text)
            false
        }
    }

    /**
     * После восстановления связи досылаем всё, что не ушло **в этой сессии**.
     *
     * @param sinceMillis начало текущей сессии: сообщения, оставшиеся
     *        `Failed` с прошлой комнаты, не должны уйти новому собеседнику.
     */
    suspend fun retryFailed(sinceMillis: Long = 0L) {
        val session = captureSession() ?: return
        _messages.value
            .filter {
                it.isMine &&
                    it.status == MessageStatus.Failed &&
                    it.sentAtMillis >= sinceMillis
            }
            .map { it.id }
            .forEach { id ->
                if (isCurrentSession(session)) retryInSession(id, session)
            }
    }

    /** Повторная отправка «не отправленного» сообщения. */
    suspend fun retry(id: String): Boolean {
        val session = captureSession() ?: return false
        return retryInSession(id, session)
    }

    private suspend fun retryInSession(id: String, session: ChatSessionSnapshot): Boolean {
        if (!isCurrentSession(session)) return false
        val message = _messages.value.firstOrNull { it.id == id } ?: return false
        if (!message.isMine || message.status != MessageStatus.Failed) return false
        if (message.imageBase64?.let { image ->
                !withContext(imageDispatcher) { imageValidator(image) }
            } == true
        ) {
            return false
        }

        updateStatus(id, MessageStatus.Sending)
        try {
            if (message.imageBase64 != null) {
                if (!withContext(imageDispatcher) { imageValidator(message.imageBase64) }) {
                    throw IllegalArgumentException("Некорректное изображение")
                }
                val chunks = withContext(imageDispatcher) {
                    val parts = splitByUtf8Bytes(message.imageBase64, IMAGE_CHUNK_BYTES)
                    parts.mapIndexed { index, part ->
                        signing.sign(
                            ChatImageChunk(
                                messageId = message.id,
                                index = index,
                                total = parts.size,
                                data = part,
                                senderId = localId,
                            ),
                            forRoom = session.roomId.orEmpty(),
                        )
                    }
                }
                ensureCurrentSession(session)
                transport.send(
                    signing.sign(
                        ChatMessageWire(
                            id = message.id,
                            text = message.text,
                            sentAtMillis = message.sentAtMillis,
                            replyTo = message.replyTo,
                            imageChunks = chunks.size,
                            senderId = localId,
                            senderName = safeLocalName,
                        ),
                        forRoom = session.roomId.orEmpty(),
                    ),
                )
                chunks.forEach { chunk ->
                    ensureCurrentSession(session)
                    transport.send(chunk)
                }
            } else {
                ensureCurrentSession(session)
                transport.send(
                    signing.sign(
                        ChatMessageWire(
                            id = message.id,
                            text = message.text,
                            sentAtMillis = message.sentAtMillis,
                            replyTo = message.replyTo,
                            senderId = localId,
                            senderName = safeLocalName,
                        ),
                        forRoom = session.roomId.orEmpty(),
                    ),
                )
            }
            ensureCurrentSession(session)
            updateStatus(id, MessageStatus.Sent)
            return true
        } catch (cancelled: CancellationException) {
            updateStatusIfCurrent(session, id, MessageStatus.Failed)
            throw cancelled
        } catch (_: Throwable) {
            updateStatusIfCurrent(session, id, MessageStatus.Failed)
            return false
        }
    }

    /** Удаление: своё сообщение удаляется и у собеседника, чужое — только локально. */
    suspend fun delete(id: String): Boolean {
        val session = captureSession() ?: return false
        val message = _messages.value.firstOrNull { it.id == id } ?: return false
        if (message.isMine) {
            try {
                if (!isCurrentSession(session)) return false
                transport.send(
                    signing.sign(ChatDelete(id = id, senderId = localId), forRoom = session.roomId.orEmpty()),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return false
            }
        }
        if (!isCurrentSession(session)) return false
        removeMessage(id)
        return true
    }

    private fun removeMessage(id: String) {
        _messages.value = _messages.value.filterNot { it.id == id }
        inbox.removePendingImage(id)
    }

    suspend fun react(id: String, emoji: String): Boolean {
        val session = captureSession() ?: return false
        if (emoji.isBlank() || emoji.length > 8) return false
        val message = _messages.value.firstOrNull { it.id == id } ?: return false
        return try {
            ensureCurrentSession(session)
            transport.send(
                signing.sign(Reaction(id, emoji, senderId = localId, senderName = safeLocalName), forRoom = session.roomId.orEmpty()),
            )
            ensureCurrentSession(session)
            val latest = _messages.value.firstOrNull { it.id == id } ?: return false
            val updated = latest.reactions.toMutableMap()
            updated[emoji] = (updated[emoji] ?: 0) + 1
            _messages.value = _messages.value.map {
                if (it.id == id) it.copy(reactions = updated) else it
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
    }

    private fun restoreEditedMessage(session: ChatSessionSnapshot, id: String, attemptedText: String, previousText: String) {
        if (!isCurrentSession(session)) return
        _messages.value = _messages.value.map { message ->
            if (message.id == id && message.text == attemptedText) message.copy(text = previousText) else message
        }
    }

    private fun updateStatusIfCurrent(session: ChatSessionSnapshot, id: String, status: MessageStatus) {
        if (isCurrentSession(session)) updateStatus(id, status)
    }

    private fun ensureCurrentSession(session: ChatSessionSnapshot) {
        if (!isCurrentSession(session)) throw StaleChatSessionException()
    }

    private fun append(message: ChatMessage) {
        if (message.isMine) inbox.rememberOwn(message.id)
        // Порядок приёма локален и надёжен: часы удалённого пира не должны
        // переставлять сообщения или вытеснять последние 200 из истории.
        val updated = _messages.value + message

        // Держим в памяти ограниченное окно, иначе долгая сессия съест RAM.
        val limited = if (updated.size > MAX_IN_MEMORY) {
            updated.takeLast(MAX_IN_MEMORY)
        } else {
            updated
        }
        _messages.value = capImageMemory(limited)
    }

    private fun updateStatus(id: String, status: MessageStatus) {
        _messages.value = _messages.value.map { message ->
            if (message.id == id) message.copy(status = status) else message
        }
    }

    /** Количество незавершённых сборок фото — для диагностики. */
    @VisibleForTesting
    internal fun pendingImageCount(): Int = inbox.pendingImageCount()

    /** Размер дедуп-множества seen — для тестов на ограничение памяти. */
    @VisibleForTesting
    internal fun trackedSeenIdCount(): Int = inbox.seenCount()

    /** Размер множества учтённых реакций — для тестов на ограничение памяти. */
    @VisibleForTesting
    internal fun trackedReactionCount(): Int = inbox.reactionCount()

    companion object {
        const val MAX_TEXT_CHARS = 4_096

        const val MAX_IN_MEMORY = 200

        /**
         * Лимит дедуп-множеств (seen / seenReactions / receivedThisSession).
         *
         * Дедуп должен покрывать всё, что реально лежит в `_messages` (≤200),
         * с запасом на вытеснение из
         * списка сообщений. Ключ реакции включает отправителя и id, поэтому
         * при 1000 видимых сообщениях лимит реакций может исчерпаться раньше —
         * повтор старой реакции после вытеснения снова накрутит счётчик;
         * защита от бесконечного роста важнее точности старых реакций.
         * Старые id за лимитом при повторной доставке не создают дубликат:
         * `onIncoming` проверяет `_messages` по id (см. `fresh`).
         */
        private const val MAX_TRACKED_IDS = 4_096

        const val MAX_STORED_IMAGES = 10
        const val PERSIST_DEBOUNCE_MS = 3_000L
        const val IMAGE_CHUNK_BYTES = 40_000
        const val MAX_PENDING_IMAGES = 8
        const val MAX_IMAGE_BASE64 = 240_000
        const val TYPING_SEND_INTERVAL_MS = 2_000L
        const val TYPING_STOP_MS = 3_000L
    }
}
