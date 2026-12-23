package dev.trainchat.chat

import androidx.annotation.VisibleForTesting
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.hasIncompleteImage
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class HistoryIssue { Read, Save, Clear, Switch }

private class StaleChatSessionException : IllegalStateException("Комната чата уже изменилась")

/** Переписка, статусы доставки и сохранение истории текущей комнаты. */
@Suppress("TooManyFunctions")
class ChatRepository(
    private val transport: RoomTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val store: MessageStore? = null,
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
    private val storageDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /** Test seam after an older page is read and before it is published. */
    @get:VisibleForTesting
    internal val olderPageGate: (suspend () -> Unit)? = null,
    /** Локализованный текст системных событий; в проде — строки из resources. */
    private val systemText: (dev.trainchat.proto.SystemEventKind, String?) -> String = ChatInbox::defaultSystemText,
    /** Identity of the peer currently in the room; tags queued outgoing records. */
    private val currentPeerKey: () -> String? = { null },
    /** Full 256-bit room binding used in signed payloads (empty -> short history room id). */
    private val signingRoomId: () -> String = { "" },
    /** Test seam: suspends activation after the page is read and before it is published. */
    @get:VisibleForTesting
    internal val activationGate: (suspend () -> Unit)? = null,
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

    private val _hasOlder = MutableStateFlow(false)
    val hasOlder: StateFlow<Boolean> = _hasOlder.asStateFlow()

    private val _loadingOlder = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = _loadingOlder.asStateFlow()

    private val _olderHistoryIssue = MutableStateFlow(false)
    val olderHistoryIssue: StateFlow<Boolean> = _olderHistoryIssue.asStateFlow()

    private val _totalCount = MutableStateFlow(0)
    val totalCount: StateFlow<Int> = _totalCount.asStateFlow()

    @Volatile
    private var oldestCursor: Long? = null

    private var job: Job? = null
    private var typingStopJob: Job? = null
    private var lastTypingSentAt = -10_000L

    /** Serializes message read/transform/commit/publish transactions. */
    private val stateMutex = Mutex()

    /** Bumped under [stateMutex] for every committed same-generation mutation. */
    private var historyRevision = 0L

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
        activationGate = activationGate,
        host = object : HistoryPersistence.Host {
            override fun onRoomSwitched(room: String) {
                // Подписи привязаны к комнате: транспорт проверяет их тем же id.
                val signing = signingRoomId().ifBlank { room }
                if (transport is SwitchableTransport) {
                    transport.setRoomBinding(room, signing)
                } else {
                    transport.setRoomId(room)
                }
                lastTypingSentAt = -10_000L
                _messages.value = emptyList()
                _unread.value = 0
                _peerTyping.value = false
                _hasOlder.value = false
                _loadingOlder.value = false
                _olderHistoryIssue.value = false
                _totalCount.value = 0
                oldestCursor = null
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
                    all = (loaded + current)
                        .associateBy { it.id }
                        .values
                        .toList()
                    all
                }
                inbox.rememberAll(all.map { it.id })
                _unread.value = all.count {
                    !it.isMine && !it.isSystem && it.status != MessageStatus.Read
                }
                _hasOlder.value = false
                _totalCount.value = all.size
                oldestCursor = null
                return all
            }

            override fun onPagedHistoryLoaded(
                loaded: List<ChatMessage>,
                oldestCursor: Long?,
                hasOlder: Boolean,
                totalCount: Int,
                unreadCount: Int,
            ): List<ChatMessage> {
                var all: List<ChatMessage> = emptyList()
                val loadedIds = loaded.mapTo(HashSet()) { it.id }
                var liveUnread = 0
                _messages.update { current ->
                    liveUnread = current.count { message ->
                        message.id !in loadedIds && message.isUnreadIncoming()
                    }
                    all = (loaded + current).associateBy { it.id }.values.toList()
                    all
                }
                inbox.rememberAll(all.map { it.id })
                this@ChatRepository.oldestCursor = oldestCursor
                _hasOlder.value = hasOlder
                _totalCount.value = maxOf(totalCount, all.size)
                _unread.value = unreadCount + liveUnread
                return all
            }

            override fun onOlderHistoryLoaded(
                older: List<ChatMessage>,
                oldestCursor: Long?,
                hasOlder: Boolean,
                totalCount: Int,
            ): List<ChatMessage> {
                var all: List<ChatMessage> = emptyList()
                _messages.update { current ->
                    all = (older + current).associateBy { it.id }.values.toList()
                    all
                }
                inbox.rememberAll(older.map { it.id })
                this@ChatRepository.oldestCursor = oldestCursor
                _hasOlder.value = hasOlder
                _totalCount.value = maxOf(totalCount, all.size)
                return all
            }

            override fun onLoadError(room: String) {
                DiagnosticsLog.add(
                    "история: файл комнаты $room не прочитан — снимок сохранён, новые сообщения ожидают восстановления",
                )
            }

            override fun onHistoryCleared() {
                lastTypingSentAt = -10_000L
                _messages.value = emptyList()
                _unread.value = 0
                _peerTyping.value = false
                _hasOlder.value = false
                _loadingOlder.value = false
                _olderHistoryIssue.value = false
                _totalCount.value = 0
                oldestCursor = null
                inbox.clearSession()
                typingStopJob?.cancel()
            }

            override suspend fun <T> withStateLock(block: suspend () -> T): T = stateMutex.withLock { block() }

            override fun onHistoryRevisionChanged() {
                historyRevision += 1
            }
        },
    )

    /**
     * Приём входящих кадров: дедуп, подтверждения, фото и служебные события.
     * Память сообщений остаётся здесь — обмен идёт через [ChatInbox.Host].
     */
    private val inbox: ChatInbox = ChatInbox(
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
        systemText = systemText,
        host = object : ChatInbox.Host {
            override val messages: List<ChatMessage> get() = _messages.value

            override fun captureSession(): ChatSessionSnapshot? = this@ChatRepository.captureSession()

            override fun isCurrentSession(session: ChatSessionSnapshot): Boolean = this@ChatRepository.isCurrentSession(session)

            override suspend fun findMessage(session: ChatSessionSnapshot, id: String): ChatMessage? = stateMutex.withLock {
                findMessageInSession(session, id)
            }

            override suspend fun append(session: ChatSessionSnapshot, message: ChatMessage): Boolean = stateMutex.withLock {
                if (!isCurrentSession(session)) return@withLock false
                val next = _messages.value + message
                if (!commitChange(session, next, upserts = listOf(message))) return@withLock false
                this@ChatRepository.append(message)
                true
            }

            override suspend fun updateStatus(
                session: ChatSessionSnapshot,
                id: String,
                status: MessageStatus,
            ): Boolean = advanceOutgoingStatus(session, id, status)

            override suspend fun editText(
                session: ChatSessionSnapshot,
                id: String,
                text: String,
            ): Boolean = mutateRecord(session, id) { it.copy(text = text) }

            override suspend fun addReaction(
                session: ChatSessionSnapshot,
                messageId: String,
                emoji: String,
                key: String,
            ): Boolean = stateMutex.withLock {
                if (!isCurrentSession(session)) return@withLock false
                val current = findMessageInSession(session, messageId) ?: return@withLock false
                if (key in current.reactionKeys) return@withLock true
                if (current.reactionKeys.size >= MAX_REACTION_KEYS ||
                    current.reactions.size >= MAX_REACTION_KEYS
                ) {
                    return@withLock false
                }
                val reactions = current.reactions.toMutableMap()
                reactions[emoji] = (reactions[emoji] ?: 0) + 1
                val updated = current.copy(
                    reactions = reactions,
                    reactionKeys = current.reactionKeys + key,
                )
                applyRecordUpdateLocked(session, updated)
            }

            override suspend fun removeMessage(session: ChatSessionSnapshot, id: String): Boolean = stateMutex.withLock {
                if (!isCurrentSession(session)) return@withLock false
                val target = findMessageInSession(session, id)
                val inWindow = _messages.value.any { it.id == id }
                val next = _messages.value.filterNot { it.id == id }
                if (!commitChange(session, next, deletes = setOf(id))) return@withLock false
                if (inWindow) {
                    this@ChatRepository.removeMessage(id)
                } else {
                    inbox.removePendingImage(id)
                }
                // Удаление непрочитанного входящего обязано снять бейдж. В pending-режиме
                // сырой stored-статус может быть уже логически прочитан room-wide markRead,
                // поэтому пересчитываем остаток от модели «стор + overlay».
                if (target?.isUnreadIncoming() == true) {
                    _unread.value = unreadAfterRemoval(session.roomId, session.generation, target)
                }
                true
            }

            override fun setUnread(session: ChatSessionSnapshot, count: Int) {
                if (isCurrentSession(session)) _unread.value = count
            }

            override fun incrementUnread(session: ChatSessionSnapshot) {
                if (isCurrentSession(session)) _unread.value += 1
            }

            override fun setPeerTyping(session: ChatSessionSnapshot, active: Boolean) {
                if (isCurrentSession(session)) _peerTyping.value = active
            }

            override suspend fun replaceImage(
                session: ChatSessionSnapshot,
                messageId: String,
                base64: String,
            ): Boolean = mutateRecord(session, messageId) {
                it.copy(imageBase64 = base64, imagePending = false)
            }
        },
    )

    /** Текущая комната истории; null — комната ещё не выбрана. */
    val historyRoom: StateFlow<String?> get() = history.room
    override val currentRoomId: String? get() = history.room.value
    private val roomId: String? get() = history.room.value
    private val historyGeneration: Int get() = history.generation
    private val signingDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.IO
    private val signing = ChatMessageSigning(identity, signingDispatcher) { signingRoom() }

    private fun signingRoom(session: ChatSessionSnapshot? = null): String = signingRoomId().ifBlank {
        (session?.roomId ?: roomId).orEmpty()
    }

    private fun captureSession(): ChatSessionSnapshot? = ChatSessionSnapshot(roomId, historyGeneration).takeIf { isChatReady(it.roomId) }

    private fun isCurrentSession(session: ChatSessionSnapshot): Boolean = session.generation == historyGeneration &&
        session.roomId == roomId &&
        isChatReady(session.roomId)

    private suspend fun persistPendingForSession(
        session: ChatSessionSnapshot,
        snapshot: List<ChatMessage>,
        deletes: Set<String> = emptySet(),
        markAllRead: Boolean = false,
        revivedIds: Set<String> = emptySet(),
        markReadIds: Set<String>? = null,
        upserts: List<ChatMessage> = emptyList(),
    ): Boolean {
        if (!history.isPendingMode()) return true
        val room = session.roomId ?: return true
        return history.persistPending(
            room = room,
            generation = session.generation,
            snapshot = snapshot,
            deletes = deletes,
            markAllRead = markAllRead,
            revivedIds = revivedIds,
            markReadIds = markReadIds,
            upserts = upserts,
        )
    }

    private suspend fun persistPaged(
        session: ChatSessionSnapshot,
        upserts: List<ChatMessage> = emptyList(),
        deletes: Set<String> = emptySet(),
    ): Boolean {
        if (store?.pagedStoreOrNull == null) return true
        val room = session.roomId ?: return true
        if (!isCurrentSession(session)) return false
        val saved = history.commitPaged(room, session.generation, upserts, deletes)
        return saved && isCurrentSession(session)
    }

    @Suppress("NestedBlockDepth", "ReturnCount")
    private suspend fun commitChange(
        session: ChatSessionSnapshot,
        nextWindow: List<ChatMessage>,
        upserts: List<ChatMessage> = emptyList(),
        deletes: Set<String> = emptySet(),
        markAllRead: Boolean = false,
        markReadIds: Set<String>? = null,
    ): Boolean {
        if (history.isPendingMode()) {
            val pendingSaved = persistPendingForSession(
                session,
                nextWindow,
                deletes,
                markAllRead,
                markReadIds = markReadIds,
                upserts = upserts,
            )
            if (!pendingSaved) {
                if (!isCurrentSession(session)) return false
                // Activation may have published and cleared the overlay while
                // this mutation was waiting. Fall back to the paged store instead
                // of reporting failure and dropping the accepted change.
                if (history.isPendingMode()) return false
                val paged = store?.pagedStoreOrNull
                val room = session.roomId
                if (paged != null && room != null) {
                    if ((upserts.isNotEmpty() || deletes.isNotEmpty()) &&
                        !persistPaged(session, upserts, deletes)
                    ) {
                        return false
                    }
                    if (markAllRead) {
                        if (!history.markAllReadPaged(room, session.generation)) return false
                    } else if (markReadIds != null && !history.markReadPaged(room, session.generation, markReadIds)) {
                        return false
                    }
                }
            }
        } else if (store?.pagedStoreOrNull != null) {
            if (!persistPaged(session, upserts, deletes)) return false
        }
        val current = isCurrentSession(session)
        if (current) historyRevision += 1
        return current
    }

    @Suppress("ReturnCount")
    private suspend fun findMessageInSession(session: ChatSessionSnapshot, id: String): ChatMessage? {
        if (!isCurrentSession(session)) return null
        _messages.value.firstOrNull { it.id == id }?.let { return it }
        val room = session.roomId ?: return null
        // In pending mode an overlay record may carry a newer edit/reaction/photo
        // for a row outside the loaded window; merge it over the authoritative base
        // so stored Read status and a completed attachment are never lost. A
        // tombstone hides the stored row just like a deferred delete.
        val pendingState = history.findPendingRecord(room, session.generation, id)
        if (pendingState?.deleted == true) return null
        val pending = pendingState?.message
        val paged = store?.pagedStoreOrNull
        val stored = if (paged != null) {
            withContext(storageDispatcher) { paged.findById(room, id) }
        } else {
            null
        }
        val found = when {
            pending != null && stored != null -> history.mergeOverBase(stored, pending)
            pending != null -> pending
            else -> stored
        } ?: return null
        return found.takeIf { isCurrentSession(session) }
    }

    private suspend fun mutateRecord(
        session: ChatSessionSnapshot,
        id: String,
        transform: (ChatMessage) -> ChatMessage,
    ): Boolean = stateMutex.withLock {
        if (!isCurrentSession(session)) return@withLock false
        val current = findMessageInSession(session, id) ?: return@withLock false
        applyRecordUpdateLocked(session, transform(current))
    }

    private suspend fun applyRecordUpdateLocked(session: ChatSessionSnapshot, updated: ChatMessage): Boolean {
        if (!isCurrentSession(session)) return false
        val inWindow = _messages.value.any { it.id == updated.id }
        val next = if (inWindow) {
            _messages.value.map { if (it.id == updated.id) updated else it }
        } else {
            _messages.value
        }
        if (!commitChange(session, next, upserts = listOf(updated))) return false
        if (inWindow) _messages.value = next
        return true
    }

    /** Loads the next older page into the in-memory window without losing recent records. */
    @Suppress("ReturnCount")
    suspend fun loadOlder(): Boolean {
        if (store?.pagedStoreOrNull == null) return false
        val session = captureSession() ?: return false
        val request = stateMutex.withLock {
            if (!isCurrentSession(session)) return false
            val cursor = oldestCursor ?: return false
            if (!_hasOlder.value || _loadingOlder.value) return false
            _loadingOlder.value = true
            cursor to historyRevision
        }
        return try {
            val outcome = history.loadOlderPage(
                room = session.roomId.orEmpty(),
                generationAtRequest = session.generation,
                beforeCursor = request.first,
                limit = HISTORY_PAGE_SIZE,
            )
            olderPageGate?.invoke()
            stateMutex.withLock {
                // A room switch, clear, or any same-generation committed mutation
                // invalidates this page; discard it without moving cursor or window.
                if (!isCurrentSession(session) || request.second != historyRevision) {
                    return@withLock false
                }
                when (outcome) {
                    is HistoryLoad.Loaded -> {
                        _olderHistoryIssue.value = false
                        _messages.update { current ->
                            (outcome.messages + current).associateBy { it.id }.values.toList()
                        }
                        inbox.rememberAll(outcome.messages.map { it.id })
                        oldestCursor = outcome.oldestCursor
                        _hasOlder.value = outcome.hasOlder
                        _totalCount.value = maxOf(outcome.totalCount, _messages.value.size)
                        true
                    }
                    HistoryLoad.Empty -> {
                        _olderHistoryIssue.value = false
                        _hasOlder.value = false
                        true
                    }
                    else -> {
                        // Stop viewport-driven retries and leave a visible manual
                        // retry affordance. A failed older-page read must not mark
                        // the whole room unreadable or suppress new writes.
                        _olderHistoryIssue.value = true
                        _hasOlder.value = false
                        false
                    }
                }
            }
        } finally {
            stateMutex.withLock {
                if (session.generation == historyGeneration && session.roomId == roomId) _loadingOlder.value = false
            }
        }
    }

    suspend fun retryOlder(): Boolean {
        if (!_olderHistoryIssue.value || _loadingOlder.value) return false
        _hasOlder.value = oldestCursor != null
        _olderHistoryIssue.value = false
        return loadOlder()
    }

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
    suspend fun switchRoom(newRoomId: String) = history.switchRoom(newRoomId)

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

    /**
     * Активирует комнату и запускает retry/resend только после того, как
     * история этого же поколения опубликована (или упала в pending-режим).
     * Иначе Connected-ветка могла выбрать очередь до загрузки окна.
     */
    fun activateRoomAndResume(sinceMillis: Long) {
        val room = roomId
        history.activateRoom()
        if (room == null) return
        val generation = historyGeneration
        scope.launch {
            history.awaitRoomLoad(room, generation)
            if (roomId != room || historyGeneration != generation || !isChatReady()) return@launch
            retryFailed(sinceMillis)
            resendReadReceipts()
        }
    }

    /** @return отправленное сообщение с итоговым статусом либо null для пустой/слишком длинной строки. */
    /**
     * Быстрый ответ принадлежит только той комнате, которая активна в этой
     * сессии. Проверка живёт в доменном слое: chat не зависит от notify.
     */
    private fun matchesRoom(expected: String?, active: String?): Boolean = !expected.isNullOrBlank() && expected == active

    suspend fun send(text: String, replyTo: String? = null): ChatMessage? = sendInRoom(null, text, replyTo)

    suspend fun sendInRoom(expectedRoomId: String, text: String): ChatMessage? = sendInRoom(expectedRoomId, text, null)

    private suspend fun sendInRoom(expectedRoomId: String?, text: String, replyTo: String?): ChatMessage? {
        val session = captureSession() ?: return null
        if (expectedRoomId != null && !matchesRoom(expectedRoomId, session.roomId)) return null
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
            recipientKey = currentPeerKey(),
        )
        val committed = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock false
            val accepted = _messages.value + message
            if (!commitChange(session, accepted, upserts = listOf(message))) return@withLock false
            append(message)
            true
        }
        if (!committed) return null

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
                    forRoom = signingRoom(session),
                ),
            )
            ensureCurrentSession(session)
            val completed = completeSendStatus(session, message.id)
            message.copy(status = completed ?: MessageStatus.Failed)
        } catch (cancelled: CancellationException) {
            // Отмена (таймаут быстрого ответа/уход из приложения) не должна
            // оставлять вечный статус «отправляется»: разрешаем retry.
            markFailedAfterCancellation(session, message.id)
            throw cancelled
        } catch (_: Throwable) {
            failSendIfInFlight(session, message.id)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Отправка фотографии: большая картинка режется на части по лимиту кадра. */
    @Suppress("ReturnCount")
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
            recipientKey = currentPeerKey(),
        )
        val committed = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock false
            val accepted = _messages.value + message
            if (!commitChange(session, accepted, upserts = listOf(message))) return@withLock false
            append(message)
            true
        }
        if (!committed) return null

        return try {
            if (!withContext(imageDispatcher) { imageValidator(base64) }) {
                failSendIfInFlight(session, message.id)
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
                        forRoom = signingRoom(session),
                    )
                }
            }

            if (!isCurrentSession(session)) {
                failSendIfInFlight(session, message.id)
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
                    forRoom = signingRoom(session),
                ),
            )
            chunks.forEach { chunk ->
                if (!isCurrentSession(session)) {
                    failSendIfInFlight(session, message.id)
                    return message.copy(status = MessageStatus.Failed)
                }
                transport.send(chunk)
            }
            ensureCurrentSession(session)
            val completed = completeSendStatus(session, message.id)
            message.copy(status = completed ?: MessageStatus.Failed)
        } catch (cancelled: CancellationException) {
            markFailedAfterCancellation(session, message.id)
            throw cancelled
        } catch (error: Throwable) {
            failSendIfInFlight(session, message.id)
            message.copy(status = MessageStatus.Failed)
        }
    }

    /** Открыли чат: сбрасываем бейдж и подтверждаем прочтение собеседнику. */
    suspend fun markRead() {
        val ackBatch = stateMutex.withLock {
            if (!isChatReady()) return@withLock null
            val session = captureSession() ?: return@withLock null
            val room = session.roomId
            val paged = store?.pagedStoreOrNull
            if (paged != null && !history.isPendingMode()) {
                if (room == null) return@withLock null
                val windowIncoming = _messages.value.filter { it.isUnreadIncoming() }
                // Неполные фото не помечаем прочитанными: признак ожидаемого
                // вложения хранится в самой записи (и переживает reopen/страницу).
                val complete = windowIncoming.filterNot { it.hasIncompleteImage }
                val ackTargets = complete
                    .filter { inbox.wasReceived(it.id) }
                    .mapNotNull { message -> message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it } }
                val readIds = complete.map { it.id }.toSet()
                val allComplete = complete.size == windowIncoming.size
                val saved = if (allComplete) {
                    history.markAllReadPaged(room, session.generation)
                } else {
                    history.markReadPaged(room, session.generation, readIds)
                }
                if (!saved || !isCurrentSession(session)) return@withLock null
                historyRevision += 1
                _messages.value = _messages.value.map {
                    if (it.id in readIds) it.copy(status = MessageStatus.Read) else it
                }
                // Частично: непрочитанные вне окна остаются в счётчике (дельта).
                // Полностью: store пометил всю комнату, кроме неполных фото —
                // их остаток берём из индекса, а не обнуляем слепо.
                _unread.value = if (allComplete) {
                    history.unreadCountPaged(room, session.generation) ?: 0
                } else {
                    (_unread.value - readIds.size).coerceAtLeast(0)
                }
                room to ackTargets
            } else {
                val toAck = _messages.value.filter { it.isUnreadIncoming() }
                val complete = toAck.filterNot { it.hasIncompleteImage }
                val ackTargets = complete
                    .filter { inbox.wasReceived(it.id) }
                    .mapNotNull { message -> message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it } }
                val readIds = complete.map { it.id }.toSet()
                val next = _messages.value.map { if (it.id in readIds) it.copy(status = MessageStatus.Read) else it }
                val markAll = complete.size == toAck.size
                if (
                    !commitChange(
                        session,
                        next,
                        upserts = next.filter { it.id in readIds },
                        // Room-wide только если исключённых неполных фото нет:
                        // иначе overlay на flush пометил бы и их.
                        markAllRead = markAll,
                        markReadIds = readIds,
                    )
                ) {
                    return@withLock null
                }
                _messages.value = next
                _unread.value = if (paged != null) {
                    val activeRoom = room.orEmpty()
                    history.pendingUnreadCount(activeRoom, session.generation) ?: if (markAll) {
                        next.count { it.isUnreadIncoming() }
                    } else {
                        (_unread.value - readIds.size).coerceAtLeast(0)
                    }
                } else {
                    _messages.value.count { it.isUnreadIncoming() }
                }
                room to ackTargets
            }
        }
        ackBatch?.let { (room, targets) -> sendReadAcks(room, targets) }
    }

    /**
     * Восстановить потерянное подтверждение прочтения после переподключения:
     * локально сообщение уже Read, поэтому обычный markRead() его не видит.
     */
    suspend fun resendReadReceipts() {
        val ackBatch = stateMutex.withLock {
            if (!isChatReady()) return@withLock null
            val session = captureSession() ?: return@withLock null
            val paged = store?.pagedStoreOrNull
            val room = session.roomId
            val storedTargets = if (paged != null && room != null && !history.isPendingMode()) {
                withContext(storageDispatcher) { paged.findReadReceiptTargets(room) }
            } else {
                emptyList()
            }
            val memoryTargets = _messages.value
                .filter {
                    !it.isMine &&
                        !it.isSystem &&
                        it.status == MessageStatus.Read &&
                        !it.hasIncompleteImage
                }
                .mapNotNull { message -> message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it } }
            (memoryTargets + storedTargets).distinctBy { it.first } to session.roomId
        }
        ackBatch?.let { (targets, room) -> sendReadAcks(room, targets) }
    }

    private suspend fun sendReadAcks(room: String?, ackTargets: List<Pair<String, String>>) {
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

        val message = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock null
            val current = findMessageInSession(session, id) ?: return@withLock null
            if (!current.isMine || current.imageBase64 != null) return@withLock null
            val updated = current.copy(text = trimmed)
            val inWindow = _messages.value.any { it.id == id }
            val edited = if (inWindow) _messages.value.map { if (it.id == id) updated else it } else _messages.value
            if (!commitChange(session, edited, upserts = listOf(updated))) return@withLock null
            if (inWindow) _messages.value = edited
            current
        } ?: return false
        return try {
            ensureCurrentSession(session)
            transport.send(
                signing.sign(ChatEdit(id = id, text = trimmed, senderId = localId), forRoom = signingRoom(session)),
            )
            ensureCurrentSession(session)
            true
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { restoreEditedMessage(session, id, trimmed, message.text) }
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
        val paged = store?.pagedStoreOrNull
        val room = session.roomId
        val recipient = currentPeerKey()
        val retryableStatuses = setOf(
            MessageStatus.Failed,
            MessageStatus.Sending,
            MessageStatus.Sent,
            MessageStatus.Delivered,
        )
        val inMemoryIds = _messages.value
            .filter {
                it.isMine &&
                    it.status in retryableStatuses &&
                    (it.sentAtMillis >= sinceMillis || (recipient != null && it.recipientKey == recipient))
            }
            .map { it.id }
        val storedIds = if (paged != null && room != null) {
            withContext(storageDispatcher) {
                paged.findRetryableMine(room, sinceMillis, recipient)
            }.filter { it.status in retryableStatuses }.map { it.id }
        } else {
            emptyList()
        }
        // Pending/overlay-режим: очередь может лежать и в базовом хранилище, и
        // в окне. Объединяем оба источника, не теряя записи до публикации истории.
        (inMemoryIds + storedIds).distinct().forEach { id ->
            if (isCurrentSession(session)) {
                retryInSession(id, session, manual = false, sinceMillis = sinceMillis)
            }
        }
    }

    /** Повторная отправка «не отправленного» сообщения. */
    suspend fun retry(id: String): Boolean {
        val session = captureSession() ?: return false
        return retryInSession(id, session, manual = true)
    }

    @Suppress("ReturnCount", "LongParameterList")
    private suspend fun retryInSession(
        id: String,
        session: ChatSessionSnapshot,
        manual: Boolean,
        sinceMillis: Long = 0L,
    ): Boolean {
        if (!isCurrentSession(session)) return false
        val found = findMessageInSession(session, id) ?: return false
        if (!found.isMine ||
            found.status !in setOf(
                MessageStatus.Failed,
                MessageStatus.Sending,
                MessageStatus.Sent,
                MessageStatus.Delivered,
            )
        ) {
            return false
        }
        // Queue ownership: a queued record addressed to a previous peer must
        // never be delivered to a replacement guest, even via manual Retry.
        val recipient = currentPeerKey()
        if (found.recipientKey == null) {
            // Legacy record without queue ownership: manual retry may assign the
            // current peer. Automatic retry may forward it only when it was queued
            // inside the current session boundary; older legacy rows stay manual.
            if (!manual && recipient != null && found.sentAtMillis < sinceMillis) return false
        } else if (recipient == null || found.recipientKey != recipient) {
            return false
        }
        if (found.imageBase64?.let { image ->
                !withContext(imageDispatcher) { imageValidator(image) }
            } == true
        ) {
            return false
        }

        val message = assignRecipientIfMissing(session, found)
        if (!startRetryStatus(session, id)) return false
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
                            forRoom = signingRoom(session),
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
                        forRoom = signingRoom(session),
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
                        forRoom = signingRoom(session),
                    ),
                )
            }
            ensureCurrentSession(session)
            val completed = completeSendStatus(session, id)
            return completed == MessageStatus.Sent ||
                completed == MessageStatus.Delivered ||
                completed == MessageStatus.Read
        } catch (cancelled: CancellationException) {
            markFailedAfterCancellation(session, id)
            throw cancelled
        } catch (_: Throwable) {
            failSendIfInFlight(session, id)
            return false
        }
    }

    /** Удаление: своё сообщение удаляется и у собеседника, чужое — только локально. */
    @Suppress("ReturnCount")
    suspend fun delete(id: String): Boolean {
        val session = captureSession() ?: return false
        val current = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock null
            findMessageInSession(session, id) ?: return@withLock null
        } ?: return false
        // Send the peer delete before committing locally: a failed transport
        // must not delete and then resurrect the record at the end of the window.
        if (current.isMine) {
            try {
                ensureCurrentSession(session)
                transport.send(
                    signing.sign(ChatDelete(id = id, senderId = localId), forRoom = signingRoom(session)),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return false
            }
        }
        return stateMutex.withLock {
            if (!isCurrentSession(session)) {
                // The room switched while a confirmed peer delete was in flight:
                // still remove the record from the persisted history of the
                // original room/generation instead of leaving a ghost there.
                val originalRoom = session.roomId ?: return@withLock false
                val deleted = history.deleteFromInactiveRoom(originalRoom, id)
                if (deleted && roomId == originalRoom) {
                    val removed = _messages.value.firstOrNull { it.id == id }
                    if (removed != null) {
                        _messages.value = _messages.value.filterNot { it.id == id }
                        inbox.removePendingImage(id)
                        if (removed.isUnreadIncoming()) {
                            _unread.value = unreadAfterRemoval(originalRoom, historyGeneration, removed)
                        }
                    }
                    historyRevision += 1
                }
                return@withLock deleted
            }
            val before = _messages.value
            val target = findMessageInSession(session, id)
            val next = before.filterNot { it.id == id }
            if (!commitChange(session, next, deletes = setOf(id))) return@withLock false
            if (before.any { it.id == id }) _messages.value = next
            inbox.removePendingImage(id)
            if (target?.isUnreadIncoming() == true) {
                _unread.value = unreadAfterRemoval(session.roomId, session.generation, target)
            }
            true
        }
    }

    private suspend fun unreadAfterRemoval(
        room: String?,
        generation: Int,
        removed: ChatMessage?,
    ): Int {
        val paged = store?.pagedStoreOrNull
        if (paged != null && room != null) {
            val currentGeneration = room == roomId && generation == historyGeneration
            if (currentGeneration && history.isPendingMode()) {
                history.pendingUnreadCount(room, generation)?.let { return it }
            }
        }
        return if (removed?.isUnreadIncoming() == true) {
            (_unread.value - 1).coerceAtLeast(0)
        } else {
            _unread.value
        }
    }

    private fun removeMessage(id: String) {
        _messages.value = _messages.value.filterNot { it.id == id }
        inbox.removePendingImage(id)
    }

    suspend fun react(id: String, emoji: String): Boolean {
        val session = captureSession() ?: return false
        if (emoji.isBlank() || emoji.length > 8) return false
        val reactionKey = "$localId|$id|$emoji"
        var alreadyReacted = false
        val committed = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock false
            val current = findMessageInSession(session, id) ?: return@withLock false
            // Повторная локальная реакция: успех без инкремента и без провода —
            // иначе счётчик расходится с собеседником. Проверяем сохранённый
            // ключ в записи: он переживает reopen/смену комнаты/вытеснение кэша.
            if (reactionKey in current.reactionKeys || inbox.hasLocalReaction(id, emoji)) {
                alreadyReacted = true
                return@withLock true
            }
            if (current.reactionKeys.size >= MAX_REACTION_KEYS ||
                current.reactions.size >= MAX_REACTION_KEYS
            ) {
                return@withLock false
            }
            val reactions = current.reactions.toMutableMap()
            reactions[emoji] = (reactions[emoji] ?: 0) + 1
            val updated = current.copy(
                reactions = reactions,
                reactionKeys = current.reactionKeys + reactionKey,
            )
            val inWindow = _messages.value.any { it.id == id }
            val next = if (inWindow) _messages.value.map { if (it.id == id) updated else it } else _messages.value
            if (!commitChange(session, next, upserts = listOf(updated))) return@withLock false
            inbox.rememberLocalReaction(id, emoji)
            if (inWindow) _messages.value = next
            true
        }
        if (alreadyReacted) return true
        if (!committed) return false
        return try {
            ensureCurrentSession(session)
            transport.send(
                signing.sign(Reaction(id, emoji, senderId = localId, senderName = safeLocalName), forRoom = signingRoom(session)),
            )
            ensureCurrentSession(session)
            true
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                rollbackReaction(session, id, emoji, reactionKey)
                inbox.forgetLocalReaction(id, emoji)
            }
            throw cancelled
        } catch (_: Throwable) {
            rollbackReaction(session, id, emoji, reactionKey)
            inbox.forgetLocalReaction(id, emoji)
            false
        }
    }

    private suspend fun rollbackReaction(session: ChatSessionSnapshot, id: String, emoji: String, key: String) {
        stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock
            val current = findMessageInSession(session, id) ?: return@withLock
            val count = current.reactions[emoji] ?: return@withLock
            val reactions = current.reactions.toMutableMap()
            if (count <= 1) reactions.remove(emoji) else reactions[emoji] = count - 1
            val reverted = current.copy(reactions = reactions, reactionKeys = current.reactionKeys - key)
            val inWindow = _messages.value.any { it.id == id }
            val next = if (inWindow) _messages.value.map { if (it.id == id) reverted else it } else _messages.value
            if (!commitChange(session, next, upserts = listOf(reverted))) return@withLock
            if (inWindow) _messages.value = next
        }
    }

    private suspend fun restoreEditedMessage(session: ChatSessionSnapshot, id: String, attemptedText: String, previousText: String) {
        stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock
            val reverted = findMessageInSession(session, id)?.takeIf { it.text == attemptedText }?.copy(text = previousText)
                ?: return@withLock
            val inWindow = _messages.value.any { it.id == id }
            val next = _messages.value.map { message ->
                if (message.id == id && message.text == attemptedText) reverted else message
            }
            if (!commitChange(session, next, upserts = listOf(reverted))) return@withLock
            if (inWindow && isCurrentSession(session)) _messages.value = next
        }
    }

    /**
     * Delivery state machine for outgoing records:
     * Sending → Sent → Delivered → Read, plus Failed from an in-flight send.
     * Higher states never move backwards; an acknowledgement may arrive before the send
     * coroutine observes its transport return.
     */
    private fun nextOutgoingStatus(current: MessageStatus, target: MessageStatus): MessageStatus? = when (target) {
        MessageStatus.Sent -> if (current == MessageStatus.Sending) MessageStatus.Sent else null
        MessageStatus.Delivered -> when (current) {
            MessageStatus.Sending, MessageStatus.Sent, MessageStatus.Delivered -> MessageStatus.Delivered
            else -> null
        }
        MessageStatus.Read -> when (current) {
            MessageStatus.Sending, MessageStatus.Sent, MessageStatus.Delivered -> MessageStatus.Read
            else -> null
        }
        MessageStatus.Failed -> if (current == MessageStatus.Sending) MessageStatus.Failed else null
        MessageStatus.Sending -> when (current) {
            MessageStatus.Failed, MessageStatus.Sending, MessageStatus.Sent -> MessageStatus.Sending
            else -> null
        }
    }

    private suspend fun advanceOutgoingStatus(
        session: ChatSessionSnapshot,
        id: String,
        target: MessageStatus,
    ): Boolean = stateMutex.withLock {
        if (!isCurrentSession(session)) return@withLock false
        val current = findMessageInSession(session, id) ?: return@withLock false
        val next = nextOutgoingStatus(current.status, target) ?: return@withLock false
        if (next == current.status) return@withLock true
        applyRecordUpdateLocked(session, current.copy(status = next))
    }

    private suspend fun completeSendStatus(session: ChatSessionSnapshot, id: String): MessageStatus? = stateMutex.withLock {
        if (!isCurrentSession(session)) return@withLock null
        val current = findMessageInSession(session, id) ?: return@withLock null
        val next = nextOutgoingStatus(current.status, MessageStatus.Sent) ?: current.status
        if (next != current.status && !applyRecordUpdateLocked(session, current.copy(status = next))) {
            return@withLock null
        }
        next
    }

    private suspend fun assignRecipientIfMissing(
        session: ChatSessionSnapshot,
        message: ChatMessage,
    ): ChatMessage {
        if (message.recipientKey != null) return message
        val recipient = currentPeerKey() ?: return message
        return stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock message
            val current = findMessageInSession(session, message.id) ?: return@withLock message
            if (current.recipientKey != null) return@withLock current
            val updated = current.copy(recipientKey = recipient)
            if (applyRecordUpdateLocked(session, updated)) updated else message
        }
    }

    private suspend fun startRetryStatus(session: ChatSessionSnapshot, id: String): Boolean = stateMutex.withLock {
        if (!isCurrentSession(session)) return@withLock false
        val current = findMessageInSession(session, id) ?: return@withLock false
        if (current.status == MessageStatus.Delivered) {
            // Re-send without downgrading: a duplicate lets the receiver confirm
            // its stored Read receipt (or delivered state) without changing status.
            return@withLock true
        }
        if (current.status != MessageStatus.Failed &&
            current.status != MessageStatus.Sending &&
            current.status != MessageStatus.Sent
        ) {
            return@withLock false
        }
        if (current.status == MessageStatus.Sending) return@withLock true
        applyRecordUpdateLocked(session, current.copy(status = MessageStatus.Sending))
    }

    private suspend fun failSendIfInFlight(session: ChatSessionSnapshot, id: String): MessageStatus? = stateMutex.withLock {
        if (!isCurrentSession(session)) return@withLock null
        val current = findMessageInSession(session, id) ?: return@withLock null
        val next = nextOutgoingStatus(current.status, MessageStatus.Failed) ?: current.status
        if (next != current.status && !applyRecordUpdateLocked(session, current.copy(status = next))) {
            return@withLock null
        }
        next
    }

    private suspend fun markFailedAfterCancellation(session: ChatSessionSnapshot, id: String) {
        withContext(NonCancellable) {
            failSendIfInFlight(session, id)
        }
    }

    private fun ensureCurrentSession(session: ChatSessionSnapshot) {
        if (!isCurrentSession(session)) throw StaleChatSessionException()
    }

    private fun append(message: ChatMessage) {
        if (message.isMine) inbox.rememberOwn(message.id)
        // История не вытесняется автоматически: пользователь удаляет её явно.
        // Размер фото ограничен при приёме, а весь список хранится в локальном
        // зашифрованном файле комнаты.
        _messages.value = _messages.value + message
    }

    private fun ChatMessage.isUnreadIncoming(): Boolean = !isMine && !isSystem && status != MessageStatus.Read

    private fun markMessageRead(message: ChatMessage): ChatMessage = if (message.isUnreadIncoming()) {
        message.copy(status = MessageStatus.Read)
    } else {
        message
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

        /**
         * Дедуп-множества ограничены независимо от сохранённой истории.
         * Повторное сообщение проверяется также по `_messages`, чтобы старый
         * id не появлялся второй раз после вытеснения из множества seen.
         */
        private const val MAX_TRACKED_IDS = 4_096

        const val PERSIST_DEBOUNCE_MS = 3_000L
        const val IMAGE_CHUNK_BYTES = 40_000
        const val MAX_PENDING_IMAGES = 8
        const val MAX_REACTION_KEYS = 64
        const val MAX_IMAGE_BASE64 = 240_000
        const val TYPING_SEND_INTERVAL_MS = 2_000L
        const val TYPING_STOP_MS = 3_000L
    }
}
