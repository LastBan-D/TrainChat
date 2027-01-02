package dev.trainchat.chat

import androidx.annotation.VisibleForTesting
import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.diag.TransferProbe
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.model.isUnreadIncoming
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.util.bestEffort
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

enum class HistoryIssue { Read, Save, Clear, Switch }

private class StaleChatSessionException : IllegalStateException("Комната чата уже изменилась")

/** Переписка, статусы доставки и сохранение истории текущей комнаты. */
@Suppress("TooManyFunctions", "LargeClass") // Staged extraction is tracked under section 6.1 of the audit.
class ChatRepository(
    private val transport: RoomTransport,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val store: MessageStore? = null,
    private val localId: String = "local",
    private val localName: String = "",
    /** Ключ подписи установки: авторство подтверждается им, а не id из сети. */
    private val identity: DeviceIdentity = SoftwareDeviceIdentity,
    /**
     * A7: если комната меняется, когда связь уже установлена, историю надо
     * прочитать сразу — второй коллектор в appGraph может не прислать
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
    private val currentPeerKey: () -> String? = transport::soleRecipient,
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
    private val recentForNotifications = MutableStateFlow<List<ChatMessage>>(emptyList())

    @Volatile
    override var latestReceivedId: String? = null
        private set
    override val notificationMessages: StateFlow<List<ChatMessage>> = recentForNotifications.asStateFlow()

    val historyIssue: StateFlow<HistoryIssue?> get() = history.issue

    private val _unread = MutableStateFlow(0)
    override val unread: StateFlow<Int> = _unread.asStateFlow()

    private val _peerTyping = MutableStateFlow(false)
    val peerTyping: StateFlow<Boolean> = _peerTyping.asStateFlow()

    private val _hasOlder = MutableStateFlow(false)
    val hasOlder: StateFlow<Boolean> = _hasOlder.asStateFlow()
    private val _hasNewer = MutableStateFlow(false)
    val hasNewer: StateFlow<Boolean> = _hasNewer.asStateFlow()

    private val _loadingOlder = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = _loadingOlder.asStateFlow()

    private val _olderHistoryIssue = MutableStateFlow(false)
    val olderHistoryIssue: StateFlow<Boolean> = _olderHistoryIssue.asStateFlow()

    private val _totalCount = MutableStateFlow(0)
    val totalCount: StateFlow<Int> = _totalCount.asStateFlow()

    @Volatile
    private var oldestCursor: Long? = null

    private var job: Job? = null

    @Volatile
    private var closed = false

    // Created only when the editor accepts a photo; no persistent worker.
    private val editorImageJob by lazy { SupervisorJob(scope.coroutineContext[Job]) }
    private val editorImageSlots = Semaphore(2)
    private var recoveredImagesJob: Job? = null
    private var typingStopJob: Job? = null

    @Volatile
    private var clearJob: Job? = null
    private var lastTypingSentAt = -10_000L

    /** Serializes message read/transform/commit/publish transactions. */
    private val stateMutex = HistoryStateLock()

    /** Serialize dependent operations without blocking unrelated IDs or room generations. */
    private val outgoingLocks = ActiveMessageLocks<ActiveSendKey>()

    /** Keeps each reconnect recovery walk single-owner while it yields between bounded pages. */
    private val retryScans = ConcurrentHashMap.newKeySet<Pair<ChatSessionSnapshot, String?>>()
    private val readReceiptScans = ConcurrentHashMap.newKeySet<Pair<ChatSessionSnapshot, String?>>()
    private val pagedReadMutex = Mutex()

    /** Incoming append waits while a room-wide read commit establishes its boundary. */
    private var pagedReadGate: CompletableDeferred<Unit>? = null

    private data class ActiveSendKey(val roomId: String?, val generation: Int, val id: String)

    private data class PagedReadBatch(
        val session: ChatSessionSnapshot,
        val readIds: Set<String>,
        val markAll: Boolean,
        val revision: Long,
        val gate: CompletableDeferred<Unit>,
    )

    private data class PagedUnreadSnapshot(val revision: Long, val count: Int?)

    private data class PagedReadPublication(
        val retryCount: Boolean,
        val ackBatch: Pair<ChatSessionSnapshot, List<Pair<String, String>>>?,
    )

    /** One active transport attempt per message and room generation. */
    private val activeOutgoingSends = ConcurrentHashMap.newKeySet<ActiveSendKey>()
    private val activeDeleteIntents = ConcurrentHashMap.newKeySet<String>()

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
                latestReceivedId = null
                recentForNotifications.value = emptyList()
                _unread.value = 0
                _peerTyping.value = false
                _hasOlder.value = false
                _hasNewer.value = false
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
                    if (store?.pagedStoreOrNull != null) all.takeLast(HISTORY_WINDOW_SIZE) else all
                }
                inbox.rememberAll(_messages.value.map { it.id })
                scheduleRecoveredImages(all)
                setRecentForNotifications(all)
                _unread.value = all.count {
                    it.isUnreadIncoming
                }
                _hasOlder.value = _messages.value.size < all.size
                _hasNewer.value = false
                _totalCount.value = all.size
                oldestCursor = null
                historyRevision += 1
                return _messages.value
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
                    val live = if (_hasNewer.value) emptyList() else current
                    liveUnread = live.count { message ->
                        message.id !in loadedIds && message.isUnreadIncoming
                    }
                    all = (loaded + live).associateBy { it.id }.values.toList()
                    all.takeLast(HISTORY_WINDOW_SIZE)
                }
                inbox.rememberAll(_messages.value.map { it.id })
                scheduleRecoveredImages(all)
                setRecentForNotifications(all)
                val truncated = all.size > HISTORY_WINDOW_SIZE
                this@ChatRepository.oldestCursor = oldestCursor.takeUnless { truncated }
                _hasOlder.value = hasOlder || truncated
                _hasNewer.value = false
                _totalCount.value = maxOf(totalCount, all.size)
                _unread.value = unreadCount + liveUnread
                historyRevision += 1
                return _messages.value
            }

            override fun onLoadError(room: String) {
                DiagnosticsLog.add(
                    "история: файл комнаты не прочитан — снимок сохранён, новые сообщения ожидают восстановления",
                )
            }

            override fun onHistoryCleared() {
                lastTypingSentAt = -10_000L
                _messages.value = emptyList()
                latestReceivedId = null
                recentForNotifications.value = emptyList()
                _unread.value = 0
                _peerTyping.value = false
                _hasOlder.value = false
                _hasNewer.value = false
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

            override fun currentHistoryRevision(): Long = historyRevision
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
                findMessageInSession(session, id, inbound = true)
            }

            override suspend fun wasDiscarded(session: ChatSessionSnapshot, id: String): Boolean? {
                val room = session.roomId ?: return false
                return history.wasDiscarded(room, session.generation, id)
            }

            override suspend fun append(session: ChatSessionSnapshot, message: ChatMessage): Boolean = stateMutex.withLock {
                if (!isCurrentSession(session)) return@withLock false
                val next = _messages.value + message
                if (!commitChange(session, next, upserts = listOf(message))) return@withLock false
                this@ChatRepository.append(message)
                true
            }

            override suspend fun appendIncoming(
                session: ChatSessionSnapshot,
                message: ChatMessage,
            ): Boolean = this@ChatRepository.appendIncoming(session, message)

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
                if (target?.isUnreadIncoming == true) {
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

            override suspend fun expireImage(session: ChatSessionSnapshot, id: String) = expirePhoto(session, id)

            override suspend fun replaceImage(
                session: ChatSessionSnapshot,
                messageId: String,
                base64: String,
            ): Boolean = stateMutex.withLock {
                if (!isCurrentSession(session)) return@withLock false
                val current = findMessageInSession(session, messageId) ?: return@withLock false
                val repaired = current.hasIncompleteImage && current.status == MessageStatus.Failed
                val updated = current.copy(
                    imageBase64 = base64,
                    imagePending = false,
                    status = if (repaired) MessageStatus.Delivered else current.status,
                )
                if (!applyRecordUpdateLocked(session, updated)) return@withLock false
                if (repaired) _unread.value += 1
                true
            }
        },
    )

    private fun scheduleRecoveredImages(loaded: List<ChatMessage>) {
        recoveredImagesJob?.cancel()
        val session = ChatSessionSnapshot(roomId, historyGeneration)
        val room = session.roomId ?: return
        val ids = loaded.filter { it.hasIncompleteImage && it.isUnreadIncoming }.mapTo(mutableSetOf()) { it.id }
        val metadata = store?.pagedStoreOrNull as? StoredUnreadMetadata
        if (ids.isEmpty() && metadata == null) return
        recoveredImagesJob = scope.launch {
            delay(ImageChunkAssembler.IMAGE_TRANSFER_TIMEOUT_MS)
            if (!ownsHistory(session)) return@launch
            if (metadata != null) ids += withContext(storageDispatcher) { metadata.unreadIncompleteIds(room) }
            ids.forEach { expirePhoto(session, it) }
        }
    }

    private suspend fun expirePhoto(session: ChatSessionSnapshot, id: String) {
        stateMutex.withLock {
            if (!ownsHistory(session) || inbox.assembling(id)) return@withLock
            val current = findMessageInSession(session, id) ?: return@withLock
            if (!current.hasIncompleteImage || !current.isUnreadIncoming || inbox.assembling(id)) return@withLock
            val expired = current.copy(status = MessageStatus.Failed)
            if (applyRecordUpdateLocked(session, expired, localRepair = true)) {
                _unread.value = (_unread.value - 1).coerceAtLeast(0)
            }
        }
    }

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

    private fun ownsHistory(session: ChatSessionSnapshot): Boolean = session.generation == historyGeneration && session.roomId == roomId

    private fun isCurrentSession(session: ChatSessionSnapshot): Boolean = ownsHistory(session) && isChatReady(session.roomId)

    private suspend fun persistPendingForSession(
        session: ChatSessionSnapshot,
        snapshot: List<ChatMessage>,
        deletes: Set<String> = emptySet(),
        markAllRead: Boolean = false,
        revivedIds: Set<String> = emptySet(),
        markReadIds: Set<String>? = null,
        upserts: List<ChatMessage> = emptyList(),
    ): Boolean {
        val room = session.roomId ?: return true
        return history.persistPending(
            requirePending = true,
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
        localRepair: Boolean = false,
    ): Boolean {
        if (store?.pagedStoreOrNull == null) return true
        val room = session.roomId ?: return true
        if (!ownsHistory(session)) return false
        val saved = history.commitPaged(room, session.generation, upserts, deletes, localRepair)
        return saved && ownsHistory(session)
    }

    @Suppress("NestedBlockDepth", "ReturnCount")
    private suspend fun commitChange(
        session: ChatSessionSnapshot,
        nextWindow: List<ChatMessage>,
        upserts: List<ChatMessage> = emptyList(),
        deletes: Set<String> = emptySet(),
        localRepair: Boolean = false,
        markAllRead: Boolean = false,
        markReadIds: Set<String>? = null,
    ): Boolean {
        val revision = historyRevision
        val started = TransferProbe.begin()
        val saved = stateMutex.duringStorage {
            persistChange(session, nextWindow, upserts, deletes, localRepair, markAllRead, markReadIds)
        }
        TransferProbe.end(TransferProbe.Phase.HISTORY_COMMIT, 0, started)
        if (!saved || revision != historyRevision) return false
        val current = ownsHistory(session)
        if (current) {
            historyRevision += 1
            if (deletes.isNotEmpty()) _totalCount.value = (_totalCount.value - deletes.size).coerceAtLeast(0)
            updateRecentForNotifications(upserts, deletes, markAllRead)
        }
        return current
    }

    @Suppress("NestedBlockDepth", "ReturnCount", "LongParameterList")
    private suspend fun persistChange(
        session: ChatSessionSnapshot,
        nextWindow: List<ChatMessage>,
        upserts: List<ChatMessage>,
        deletes: Set<String>,
        localRepair: Boolean,
        markAllRead: Boolean,
        markReadIds: Set<String>?,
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
                if (!ownsHistory(session)) return false
                // Activation may have published and cleared the overlay while
                // this mutation was waiting. Fall back to the paged store instead
                // of reporting failure and dropping the accepted change.
                if (history.isPendingMode()) return false
                val paged = store?.pagedStoreOrNull
                val room = session.roomId
                if (paged != null && room != null) {
                    if ((upserts.isNotEmpty() || deletes.isNotEmpty()) &&
                        !persistPaged(session, upserts, deletes, localRepair)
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
            if (!persistPaged(session, upserts, deletes, localRepair)) return false
        }
        return true
    }

    private suspend fun appendIncoming(session: ChatSessionSnapshot, message: ChatMessage): Boolean {
        while (true) {
            var waitForReadCommit: CompletableDeferred<Unit>? = null
            val appended = stateMutex.withLock {
                if (!isCurrentSession(session)) return@withLock false
                val gate = pagedReadGate
                if (gate != null) {
                    waitForReadCommit = gate
                    return@withLock null
                }
                val next = _messages.value + message
                if (!commitChange(session, next, upserts = listOf(message))) return@withLock false
                append(message)
                _unread.value += 1
                true
            }
            if (appended != null) return appended
            waitForReadCommit?.await()
        }
    }

    private fun activeSendKey(session: ChatSessionSnapshot, id: String) = ActiveSendKey(session.roomId, session.generation, id)

    @Suppress("ReturnCount")
    internal suspend fun containsReplyTarget(room: String, id: String): Boolean {
        val session = captureSession() ?: return true
        if (session.roomId != room) return true
        return stateMutex.withLock { findMessageInSession(session, id) != null }
    }

    private suspend fun findMessageInSession(
        session: ChatSessionSnapshot,
        id: String,
        inbound: Boolean = false,
    ): ChatMessage? {
        if (!ownsHistory(session)) return null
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
            withContext(storageDispatcher) { paged.lookup(room, id) }.getOrElse {
                if (!history.isPendingMode()) {
                    history.reportReadFailure(room, session.generation)
                    if (inbound) throw IncomingHistoryUnavailable()
                    return null
                }
                null
            }
        } else {
            null
        }
        val found = when {
            pending != null && stored != null -> history.mergeOverBase(stored, pending)
            pending != null -> pending
            else -> stored
        }
        return found?.takeIf { ownsHistory(session) }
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

    private suspend fun applyRecordUpdateLocked(
        session: ChatSessionSnapshot,
        updated: ChatMessage,
        localRepair: Boolean = false,
    ): Boolean {
        if (!ownsHistory(session)) return false
        val inWindow = _messages.value.any { it.id == updated.id }
        val next = if (inWindow) {
            _messages.value.map { if (it.id == updated.id) updated else it }
        } else {
            _messages.value
        }
        if (!commitChange(session, next, upserts = listOf(updated), localRepair = localRepair)) return false
        if (inWindow) _messages.value = next
        return true
    }

    private enum class HistoryDirection { Older, Newer, Recent }

    private data class HistoryWindowRequest(val cursor: Long?, val anchorId: String?, val revision: Long)

    /** Loads an adjacent page. At the window limit, evicts the opposite edge from memory. */
    suspend fun loadOlder(): Boolean = loadHistoryWindow(HistoryDirection.Older)

    suspend fun loadNewer(): Boolean = loadHistoryWindow(HistoryDirection.Newer)

    suspend fun openRecentHistory(): Boolean = loadHistoryWindow(HistoryDirection.Recent)

    private fun historyAvailable(direction: HistoryDirection, retry: Boolean, hasAnchor: Boolean): Boolean = when (direction) {
        HistoryDirection.Older -> (oldestCursor != null || hasAnchor) &&
            (_hasOlder.value || (retry && _olderHistoryIssue.value))
        HistoryDirection.Newer, HistoryDirection.Recent -> _hasNewer.value
    }

    @Suppress("ReturnCount")
    private suspend fun loadHistoryWindow(direction: HistoryDirection, retry: Boolean = false): Boolean {
        if (store?.pagedStoreOrNull == null) return false
        val session = captureSession() ?: return false
        val room = session.roomId ?: return false
        val request = stateMutex.withLock {
            if (!isCurrentSession(session) || _loadingOlder.value) return false
            val anchor = if (direction == HistoryDirection.Older) _messages.value.firstOrNull() else _messages.value.lastOrNull()
            if (!historyAvailable(direction, retry, anchor != null)) return false
            _loadingOlder.value = true
            HistoryWindowRequest(oldestCursor, anchor?.id, historyRevision)
        }
        return try {
            var revision = request.revision
            var published = false
            for (attempt in 0..1) {
                var actualDirection = direction
                val outcome = when (direction) {
                    HistoryDirection.Older -> {
                        val loaded = history.loadOlderPage(room, session.generation, request.cursor, HISTORY_PAGE_SIZE, request.anchorId)
                        olderPageGate?.invoke()
                        loaded
                    }
                    HistoryDirection.Newer -> {
                        val loaded = request.anchorId?.let { history.loadNewerPage(room, session.generation, it, HISTORY_PAGE_SIZE) }
                        if (loaded == null || loaded == HistoryLoad.Empty) {
                            actualDirection = HistoryDirection.Recent
                            history.loadRecentPage(room, session.generation, HISTORY_PAGE_SIZE)
                        } else {
                            loaded
                        }
                    }
                    HistoryDirection.Recent -> history.loadRecentPage(room, session.generation, HISTORY_PAGE_SIZE)
                }
                val retryRead = stateMutex.withLock {
                    if (!isCurrentSession(session)) return@withLock false
                    if (revision == historyRevision) {
                        published = publishHistoryWindow(actualDirection, outcome)
                        return@withLock false
                    }
                    // Refresh once after a concurrent status update, never across a moved boundary.
                    val edge = if (direction == HistoryDirection.Older) _messages.value.firstOrNull() else _messages.value.lastOrNull()
                    revision = historyRevision
                    attempt == 0 && request.anchorId == edge?.id && oldestCursor == request.cursor
                }
                if (!retryRead) break
            }
            published
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    if (session.generation == historyGeneration && session.roomId == roomId) _loadingOlder.value = false
                }
            }
        }
    }

    private fun publishHistoryWindow(direction: HistoryDirection, outcome: HistoryLoad): Boolean {
        if (outcome == HistoryLoad.Empty && direction != HistoryDirection.Newer) {
            if (direction == HistoryDirection.Recent) {
                _messages.value = emptyList()
                _hasNewer.value = false
                oldestCursor = null
            }
            _olderHistoryIssue.value = false
            _hasOlder.value = false
            return true
        }
        if (outcome !is HistoryLoad.Loaded) {
            if (direction == HistoryDirection.Older) {
                _olderHistoryIssue.value = true
                _hasOlder.value = false
            }
            return false
        }
        val current = _messages.value
        val merged = when (direction) {
            HistoryDirection.Older -> (outcome.messages + current).associateBy { it.id }.values.toList()
            HistoryDirection.Newer -> (current + outcome.messages).distinctBy { it.id }
            HistoryDirection.Recent -> outcome.messages
        }
        val truncated = merged.size > HISTORY_WINDOW_SIZE
        _messages.value = if (direction == HistoryDirection.Older) {
            merged.take(HISTORY_WINDOW_SIZE)
        } else {
            merged.takeLast(HISTORY_WINDOW_SIZE)
        }
        when (direction) {
            HistoryDirection.Older -> {
                oldestCursor = outcome.oldestCursor
                _hasOlder.value = outcome.hasOlder
                _hasNewer.value = _hasNewer.value || truncated
            }
            HistoryDirection.Newer -> {
                if (truncated) oldestCursor = null
                _hasOlder.value = _hasOlder.value || truncated
                _hasNewer.value = outcome.hasNewer
            }
            HistoryDirection.Recent -> {
                oldestCursor = outcome.oldestCursor.takeUnless { truncated }
                _hasOlder.value = outcome.hasOlder || truncated
                _hasNewer.value = false
                setRecentForNotifications(merged)
            }
        }
        inbox.rememberAll(outcome.messages.map { it.id })
        _olderHistoryIssue.value = false
        val knownTotal = if (outcome.migrationPending) _totalCount.value else 0
        _totalCount.value = maxOf(knownTotal, outcome.totalCount, _messages.value.size)
        return true
    }

    suspend fun retryOlder(): Boolean = _olderHistoryIssue.value && loadHistoryWindow(HistoryDirection.Older, retry = true)

    @Synchronized
    fun start() {
        if (closed || job?.isActive == true) return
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
     * Вызывается из appGraph при `ConnectionStatus.Connected`.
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
        val owner = currentPeerKey()
        scope.launch {
            history.awaitRoomLoad(room, generation)
            if (owner != currentPeerKey()) return@launch
            if (roomId != room || historyGeneration != generation || !isChatReady()) return@launch
            retryFailed(sinceMillis)
            if (roomId == room && historyGeneration == generation && owner == currentPeerKey()) resendReadReceipts()
        }
    }

    /** @return отправленное сообщение с итоговым статусом либо null для пустой/слишком длинной строки. */
    /**
     * Быстрый ответ принадлежит только той комнате, которая активна в этой
     * сессии. Проверка живёт в доменном слое: chat не зависит от notify.
     */
    private fun matchesRoom(expected: String?, active: String?): Boolean = !expected.isNullOrBlank() && expected == active

    private suspend fun awaitPendingClear() {
        val pending = clearJob ?: return
        pending.join()
        if (clearJob === pending) clearJob = null
    }

    /** A clear can advance history in place. Never carry the send into a different room. */
    private suspend fun outgoingContext(): Pair<ChatSessionSnapshot, String?>? {
        val requested = expectedRoom?.invoke() ?: roomId
        val before = captureSession()
        val owner = currentPeerKey()
        val clearing = clearJob != null
        awaitPendingClear()
        val session = captureSession() ?: return null
        if (requested != session.roomId) return null
        val afterClear = clearing && before != null && session == before.copy(generation = before.generation + 1)
        if (before != null && session != before && !afterClear) return null
        return session to owner
    }

    private suspend fun sendOwned(session: ChatSessionSnapshot, message: ChatMessage, frame: dev.trainchat.proto.Message) {
        ensureCurrentSession(session)
        val owner = message.recipientKey
        if (transport is PeerTargetedRoomTransport && owner != null) {
            transport.sendToPeer(frame, owner)
        } else {
            check(!transport.requiresRecipient && owner == currentPeerKey())
            transport.send(frame)
        }
    }

    private suspend fun deletionPending(session: ChatSessionSnapshot, id: String): Boolean {
        val room = session.roomId ?: return false
        if (deleteOperationKey(room, id) in activeDeleteIntents) return true
        val outbox = store as? PendingDeleteStore ?: return false
        return withContext(storageDispatcher) {
            outbox.hasPendingDelete(room, id) ?: true
        }
    }

    suspend fun send(text: String, replyTo: String? = null): ChatMessage? = sendInRoom(null, text, replyTo)

    suspend fun sendInRoom(expectedRoomId: String, text: String): ChatMessage? = sendInRoom(expectedRoomId, text, null)

    @Suppress("ReturnCount")
    private suspend fun sendInRoom(expectedRoomId: String?, text: String, replyTo: String?): ChatMessage? {
        val (session, owner) = outgoingContext() ?: return null
        if (expectedRoomId != null && (!matchesRoom(expectedRoomId, session.roomId) || owner != currentPeerKey())) return null
        val body = text.trim()
        if (body.isEmpty() || body.length > MAX_TEXT_CHARS || !validReplyTo(replyTo)) return null

        val message = ChatMessage(
            id = newId(),
            text = body,
            sentAtMillis = clock(),
            isMine = true,
            status = MessageStatus.Sending,
            replyTo = replyTo,
            senderId = localId,
            senderName = safeLocalName,
            recipientKey = owner,
        )
        val sendKey = activeSendKey(session, message.id)
        if (!activeOutgoingSends.add(sendKey)) return null
        return try {
            outgoingLocks.withLock(sendKey) send@{
                val committed = stateMutex.withLock state@{
                    if (!isCurrentSession(session)) return@state false
                    val accepted = _messages.value + message
                    if (!commitChange(session, accepted, upserts = listOf(message))) return@state false
                    append(message)
                    true
                }
                if (!committed) return@send null

                try {
                    ensureCurrentSession(session)
                    sendOwned(
                        session,
                        message,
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
        } finally {
            activeOutgoingSends.remove(sendKey)
        }
    }

    /**
     * Once the editor has prepared a photo, transfer belongs to the repository
     * session rather than the visible Compose screen. Starting undispatched
     * captures the outgoing room/generation before the caller can navigate.
     * The existing send path still checks that generation before every frame.
     */
    internal suspend fun sendImageFromEditor(base64: String, caption: String, replyTo: String?): ChatMessage? {
        if (closed) return null
        return scope.async(editorImageJob, start = CoroutineStart.UNDISPATCHED) {
            ensureActive()
            if (closed || !editorImageSlots.tryAcquire()) return@async null
            try {
                sendImage(base64, caption, replyTo)
            } finally {
                editorImageSlots.release()
            }
        }.await()
    }

    /** Отправка фотографии: большая картинка режется на части по лимиту кадра. */
    @Suppress("ReturnCount")
    suspend fun sendImage(
        base64: String,
        caption: String = "",
        replyTo: String? = null,
    ): ChatMessage? {
        val (session, owner) = outgoingContext() ?: return null
        if (base64.isBlank() || base64.length > MAX_IMAGE_BASE64) return null

        val text = caption.trim()
        if (text.length > MAX_TEXT_CHARS || !validReplyTo(replyTo)) return null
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
            recipientKey = owner,
        )
        val sendKey = activeSendKey(session, message.id)
        if (!activeOutgoingSends.add(sendKey)) return null
        return try {
            outgoingLocks.withLock(sendKey) send@{
                val committed = stateMutex.withLock state@{
                    if (!isCurrentSession(session)) return@state false
                    val accepted = _messages.value + message
                    if (!commitChange(session, accepted, upserts = listOf(message))) return@state false
                    append(message)
                    true
                }
                if (!committed) return@send null

                runCatching {
                    if (!withContext(imageDispatcher) { imageValidator(base64) }) {
                        failSendIfInFlight(session, message.id)
                        return@send message.copy(status = MessageStatus.Failed)
                    }
                    // Тяжёлая нарезка и подпись чанков (Keystore — IPC) уходят с
                    // главного потока: 2 МБ текста на Main — jank. Внутри try:
                    // отмена на этой точке не должна оставлять сообщение в `Sending`.
                    val chunks = withContext(imageDispatcher) {
                        val parts = splitByUtf8Bytes(base64, IMAGE_SEND_CHUNK_BYTES)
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
                        return@send message.copy(status = MessageStatus.Failed)
                    }
                    sendOwned(
                        session,
                        message,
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
                            return@send message.copy(status = MessageStatus.Failed)
                        }
                        sendOwned(session, message, chunk)
                    }
                    ensureCurrentSession(session)
                    val completed = completeSendStatus(session, message.id)
                    message.copy(status = completed ?: MessageStatus.Failed)
                }.getOrElse { error ->
                    if (error is CancellationException) {
                        markFailedAfterCancellation(session, message.id)
                        throw error
                    }
                    if (error is Error) throw error
                    failSendIfInFlight(session, message.id)
                    message.copy(status = MessageStatus.Failed)
                }
            }
        } finally {
            activeOutgoingSends.remove(sendKey)
        }
    }

    /** Открыли чат: сбрасываем бейдж и подтверждаем прочтение собеседнику. */
    suspend fun markRead() {
        val paged = store?.pagedStoreOrNull
        if (paged != null && !history.isPendingMode()) {
            markReadPaged()
            return
        }
        val ackBatch = stateMutex.withLock {
            if (!isChatReady()) return@withLock null
            val session = captureSession() ?: return@withLock null
            val room = session.roomId
            val toAck = _messages.value.filter { it.isUnreadIncoming }
            val complete = toAck.filterNot { it.hasIncompleteImage }
            val ackTargets = complete
                .filter { inbox.wasReceived(it.id) }
                .mapNotNull { message -> message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it } }
            val readIds = complete.map { it.id }.toSet()
            val next = _messages.value.map { if (it.id in readIds) it.copy(status = MessageStatus.Read) else it }
            val markAll = !_hasNewer.value && complete.size == toAck.size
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
                stateMutex.duringStorage { history.pendingUnreadCount(activeRoom, session.generation) } ?: if (markAll) {
                    next.count { it.isUnreadIncoming }
                } else {
                    (_unread.value - readIds.size).coerceAtLeast(0)
                }
            } else {
                _messages.value.count { it.isUnreadIncoming }
            }
            session to ackTargets
        }
        ackBatch?.let { (session, targets) -> sendReadAcks(session, targets) }
    }

    /** Paged storage is touched outside [stateMutex]; new incoming appends wait behind [pagedReadGate]. */
    private suspend fun markReadPaged() = pagedReadMutex.withLock pagedRead@{
        val batch = capturePagedReadBatch() ?: return@pagedRead

        try {
            val room = batch.session.roomId ?: return@pagedRead
            val saved = persistPagedReadBatch(batch, room)
            if (!saved || !isCurrentSession(batch.session)) return@pagedRead

            while (true) {
                val unreadSnapshot = readPagedUnreadSnapshot(batch) ?: if (batch.markAll) return@pagedRead else null
                val publication = publishPagedReadBatch(batch, unreadSnapshot)
                if (publication.retryCount) continue
                publication.ackBatch?.let { (session, targets) -> sendReadAcks(session, targets) }
                return@pagedRead
            }
        } finally {
            withContext(NonCancellable) {
                stateMutex.withLock {
                    if (pagedReadGate === batch.gate) pagedReadGate = null
                }
                batch.gate.complete(Unit)
            }
        }
    }

    private suspend fun capturePagedReadBatch(): PagedReadBatch? = stateMutex.withLock {
        if (!isChatReady() || pagedReadGate != null) return@withLock null
        val session = captureSession() ?: return@withLock null
        if (session.roomId == null) return@withLock null
        val incoming = _messages.value.filter { it.isUnreadIncoming }
        val complete = incoming.filterNot { it.hasIncompleteImage }
        val gate = CompletableDeferred<Unit>()
        pagedReadGate = gate
        PagedReadBatch(
            session = session,
            readIds = complete.mapTo(mutableSetOf()) { it.id },
            markAll = !_hasNewer.value && complete.size == incoming.size,
            revision = historyRevision,
            gate = gate,
        )
    }

    private suspend fun persistPagedReadBatch(batch: PagedReadBatch, room: String): Boolean = if (batch.markAll) {
        history.markAllReadPaged(room, batch.session.generation)
    } else {
        history.markReadPaged(room, batch.session.generation, batch.readIds)
    }

    private suspend fun readPagedUnreadSnapshot(batch: PagedReadBatch): PagedUnreadSnapshot? {
        if (!batch.markAll) return PagedUnreadSnapshot(batch.revision, null)
        val revision = stateMutex.withLock {
            if (isCurrentSession(batch.session)) historyRevision else null
        } ?: return null
        val room = batch.session.roomId ?: return null
        return PagedUnreadSnapshot(revision, history.unreadCountPaged(room, batch.session.generation))
    }

    private suspend fun publishPagedReadBatch(
        batch: PagedReadBatch,
        unreadSnapshot: PagedUnreadSnapshot?,
    ): PagedReadPublication {
        var retryCount = false
        val ackBatch = stateMutex.withLock {
            if (!isCurrentSession(batch.session)) return@withLock null
            if (unreadSnapshot?.count != null && historyRevision != unreadSnapshot.revision) {
                retryCount = true
                return@withLock null
            }
            val revisionChanged = historyRevision != batch.revision
            val current = _messages.value
            val eligibleIds = when {
                batch.markAll -> current.filter { it.isUnreadIncoming && !it.hasIncompleteImage }.mapTo(mutableSetOf()) { it.id }
                revisionChanged -> current.asSequence()
                    .filter { it.id in batch.readIds && it.isUnreadIncoming && !it.hasIncompleteImage }
                    .mapTo(mutableSetOf()) { it.id }
                else -> batch.readIds
            }
            val readNow = current.filter { it.id in eligibleIds && it.isUnreadIncoming && !it.hasIncompleteImage }
            val readIds = readNow.mapTo(mutableSetOf()) { it.id }
            if (readIds.isNotEmpty()) {
                historyRevision += 1
                updateRecentForNotifications(readNow.map { it.copy(status = MessageStatus.Read) }, emptySet(), batch.markAll)
                _messages.value = current.map { if (it.id in readIds) it.copy(status = MessageStatus.Read) else it }
            }
            _unread.value = unreadSnapshot?.count ?: (_unread.value - readIds.size).coerceAtLeast(0)
            val ackTargets = readNow
                .filter { inbox.wasReceived(it.id) }
                .mapNotNull { message -> message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it } }
            batch.session to ackTargets
        }
        return PagedReadPublication(retryCount, ackBatch)
    }

    /**
     * Восстановить потерянное подтверждение прочтения после переподключения:
     * локально сообщение уже Read, поэтому обычный markRead() его не видит.
     */
    suspend fun resendReadReceipts() {
        val session = stateMutex.snapshot {
            if (isChatReady()) captureSession() else null
        } ?: return
        val scan = session to currentPeerKey()
        if (!readReceiptScans.add(scan)) return
        try {
            val paged = store?.pagedStoreOrNull
            val room = session.roomId
            val memoryTargets = stateMutex.snapshot {
                if (!isCurrentSession(session)) return@snapshot emptyList()
                _messages.value.filter {
                    !it.isMine && !it.isSystem && it.status == MessageStatus.Read && !it.hasIncompleteImage
                }.mapNotNull { message ->
                    message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it }
                }
            }
            val sentIds = mutableSetOf<String>()
            var pendingTargets = memoryTargets.distinctBy { it.first }
            var cursor: MessageScanCursor? = null
            var storeDone = paged == null || room == null || history.isPendingMode()
            while (isCurrentSession(session) && scan.second == currentPeerKey()) {
                if (pendingTargets.isEmpty() && !storeDone) {
                    val page = withContext(storageDispatcher) {
                        paged!!.findReadReceiptTargetsPage(room!!, cursor, RECOVERY_SCAN_PAGE_SIZE)
                    }
                    if (page == null) {
                        history.reportReadFailure(room!!, session.generation)
                        return
                    }
                    val previous = cursor
                    val next = page.nextCursor
                    if (previous != null &&
                        next != null &&
                        compareValuesBy(next, previous, MessageScanCursor::sentAtMillis, MessageScanCursor::id) <= 0
                    ) {
                        return
                    }
                    pendingTargets = page.items
                    cursor = page.nextCursor
                    storeDone = cursor == null
                }
                if (pendingTargets.isEmpty() && storeDone) break
                val batch = pendingTargets.take(RECOVERY_SCAN_PAGE_SIZE)
                pendingTargets = pendingTargets.drop(RECOVERY_SCAN_PAGE_SIZE)
                val targets = batch.distinctBy { it.first }.filter { sentIds.add(it.first) }
                if (targets.isNotEmpty()) sendReadAcks(session, targets)
                if (pendingTargets.isNotEmpty() || !storeDone) yield()
            }
        } finally {
            readReceiptScans.remove(scan)
        }
    }

    private suspend fun sendReadAcks(session: ChatSessionSnapshot, ackTargets: List<Pair<String, String>>) {
        if (ackTargets.isEmpty() || !isCurrentSession(session)) return
        val domain = signingRoom(session)
        for ((id, author) in ackTargets) {
            if (!isCurrentSession(session) || domain != signingRoom(session)) break
            bestEffort {
                val signed = signing.sign(
                    ChatAck(id = id, read = true, senderId = localId, to = author),
                    forRoom = domain,
                )
                if (isCurrentSession(session) && domain == signingRoom(session)) transport.send(signed)
            }
        }
    }

    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        editorImageJob.cancel()
        // B: сначала фиксируем последние сообщения, потом отменяем задачи.
        recoveredImagesJob?.cancel()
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
        val request = scope.launch(start = CoroutineStart.LAZY) { history.clear() }
        clearJob = request
        request.invokeOnCompletion {
            if (clearJob === request) clearJob = null
        }
        request.start()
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
        if (deleteOperationKey(session.roomId.orEmpty(), id) in activeDeleteIntents) return false
        if (!transport.requiresRecipient && currentPeerKey() == null) return editLocked(session, id, newText)
        return outgoingLocks.withLock(activeSendKey(session, id)) {
            editLocked(session, id, newText)
        }
    }

    private suspend fun editLocked(session: ChatSessionSnapshot, id: String, newText: String): Boolean {
        if (deletionPending(session, id)) return false
        val trimmed = newText.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_TEXT_CHARS) return false

        val message = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock null
            val current = findMessageInSession(session, id) ?: return@withLock null
            if (!current.isMine || current.imageBase64 != null) return@withLock null
            if (transport.requiresRecipient && current.recipientKey == null) return@withLock null
            val updated = current.copy(text = trimmed)
            val inWindow = _messages.value.any { it.id == id }
            val edited = if (inWindow) _messages.value.map { if (it.id == id) updated else it } else _messages.value
            if (!commitChange(session, edited, upserts = listOf(updated))) return@withLock null
            if (inWindow) _messages.value = edited
            current
        } ?: return false
        return try {
            ensureCurrentSession(session)
            sendOwned(
                session,
                message,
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
    @Suppress("NestedBlockDepth")
    suspend fun retryFailed(sinceMillis: Long = 0L) {
        val session = captureSession() ?: return
        val scan = session to currentPeerKey()
        if (!retryScans.add(scan)) return
        try {
            val paged = store?.pagedStoreOrNull
            val room = session.roomId
            val recipient = currentPeerKey()
            val retryableStatuses = setOf(
                MessageStatus.Failed,
                MessageStatus.Sending,
                MessageStatus.Sent,
                MessageStatus.Delivered,
            )
            val inMemoryIds = _messages.value.filter {
                it.isMine &&
                    it.status in retryableStatuses &&
                    (it.sentAtMillis >= sinceMillis || (recipient != null && it.recipientKey == recipient))
            }.map { it.id }
            var pendingIds = inMemoryIds.distinct()
            val attemptedIds = mutableSetOf<String>()
            var cursor: MessageScanCursor? = null
            var storeDone = paged == null || room == null
            while (isCurrentSession(session) && scan.second == currentPeerKey()) {
                if (pendingIds.isEmpty() && !storeDone) {
                    val page = withContext(storageDispatcher) {
                        paged!!.findRetryableIdsPage(room!!, sinceMillis, recipient, cursor, RECOVERY_SCAN_PAGE_SIZE)
                    }
                    if (page == null) {
                        history.reportReadFailure(room!!, session.generation)
                        return
                    }
                    val previous = cursor
                    val next = page.nextCursor
                    if (previous != null &&
                        next != null &&
                        compareValuesBy(next, previous, MessageScanCursor::sentAtMillis, MessageScanCursor::id) <= 0
                    ) {
                        return
                    }
                    pendingIds = page.items
                    cursor = page.nextCursor
                    storeDone = cursor == null
                }
                if (pendingIds.isEmpty() && storeDone) break
                val batch = pendingIds.take(RECOVERY_SCAN_PAGE_SIZE)
                pendingIds = pendingIds.drop(RECOVERY_SCAN_PAGE_SIZE)
                for (id in batch.distinct().filter { attemptedIds.add(it) }) {
                    if (isCurrentSession(session)) retryInSession(id, session, manual = false, sinceMillis = sinceMillis)
                }
                if (pendingIds.isNotEmpty() || !storeDone) yield()
            }
        } finally {
            retryScans.remove(scan)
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
        val sendKey = activeSendKey(session, id)
        if (!activeOutgoingSends.add(sendKey)) return false
        return try {
            if (deleteOperationKey(session.roomId.orEmpty(), id) in activeDeleteIntents) return false
            outgoingLocks.withLock(activeSendKey(session, id)) { retryInSessionActive(id, session, manual, sinceMillis) }
        } finally {
            activeOutgoingSends.remove(sendKey)
        }
    }

    @Suppress("ReturnCount", "LongParameterList")
    private suspend fun retryInSessionActive(
        id: String,
        session: ChatSessionSnapshot,
        manual: Boolean,
        sinceMillis: Long,
    ): Boolean {
        if (!isCurrentSession(session)) return false
        if (deletionPending(session, id)) return false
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

        val message = assignRecipientIfMissing(session, found, recipient)
        if (!startRetryStatus(session, id)) return false
        try {
            if (message.imageBase64 != null) {
                val chunks = withContext(imageDispatcher) {
                    val parts = splitByUtf8Bytes(message.imageBase64, IMAGE_SEND_CHUNK_BYTES)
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
                sendOwned(
                    session,
                    message,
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
                    sendOwned(session, message, chunk)
                }
            } else {
                ensureCurrentSession(session)
                sendOwned(
                    session,
                    message,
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
    suspend fun delete(id: String): Boolean {
        val session = captureSession() ?: return false
        if (deleteOperationKey(session.roomId.orEmpty(), id) in activeDeleteIntents) return false
        return outgoingLocks.withLock(activeSendKey(session, id)) {
            deleteLocked(session, id)
        }
    }

    @Suppress("ReturnCount")
    private suspend fun deleteLocked(session: ChatSessionSnapshot, id: String): Boolean {
        val current = stateMutex.withLock {
            if (!isCurrentSession(session)) return@withLock null
            findMessageInSession(session, id) ?: return@withLock null
        } ?: return false
        if (!current.isMine || current.recipientKey.isNullOrBlank()) {
            // Legacy rows without recipient ownership can be removed locally,
            // but their delete is never broadcast to the currently connected peer.
            return commitDeleteLocally(session, id)
        }
        val outbox = store as? PendingDeleteStore ?: return false
        val targetedTransport = transport as? PeerTargetedRoomTransport ?: return false
        val room = session.roomId ?: return false
        val intent = PendingDeleteIntent(
            roomId = room,
            messageId = id,
            recipientKey = current.recipientKey,
            signingRoomId = signingRoom(session),
        )
        val operationKey = deleteOperationKey(room, id)
        if (!activeDeleteIntents.add(operationKey)) return false
        try {
            val durable = withContext(storageDispatcher) { outbox.rememberPendingDelete(intent) }
            if (!durable || !isCurrentSession(session) || currentPeerKey() != intent.recipientKey) return false
            try {
                targetedTransport.sendToPeer(
                    signing.sign(ChatDelete(id = id, senderId = localId), forRoom = intent.signingRoomId),
                    intent.recipientKey,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return false
            }
            if (!commitDeleteLocally(session, id)) return false
            withContext(storageDispatcher) { outbox.completePendingDelete(intent) }
            return true
        } finally {
            activeDeleteIntents.remove(operationKey)
        }
    }

    /** Resume durable deletes only when the original room and peer identity are connected. */
    suspend fun retryPendingDeletes() {
        val outbox = store as? PendingDeleteStore ?: return
        val targetedTransport = transport as? PeerTargetedRoomTransport ?: return
        val intents = withContext(storageDispatcher) { outbox.pendingDeleteIntents() } ?: return
        for (intent in intents) {
            val session = captureSession() ?: return
            val operationKey = deleteOperationKey(intent.roomId, intent.messageId)
            if (!matchesDeleteSession(intent, session) || !activeDeleteIntents.add(operationKey)) continue
            try {
                outgoingLocks.withLock(activeSendKey(session, intent.messageId)) {
                    if (!matchesDeleteSession(intent, session)) return@withLock
                    targetedTransport.sendToPeer(
                        signing.sign(
                            ChatDelete(id = intent.messageId, senderId = localId),
                            forRoom = intent.signingRoomId,
                        ),
                        intent.recipientKey,
                    )
                    if (commitDeleteLocally(session, intent.messageId)) {
                        withContext(storageDispatcher) { outbox.completePendingDelete(intent) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Keep the durable intent; a later reconnect can retry the same peer.
            } finally {
                activeDeleteIntents.remove(operationKey)
            }
        }
    }

    @Suppress("ReturnCount")
    private suspend fun commitDeleteLocally(session: ChatSessionSnapshot, id: String): Boolean {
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
                        if (removed.isUnreadIncoming) {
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
            if (target?.isUnreadIncoming == true) {
                _unread.value = unreadAfterRemoval(session.roomId, session.generation, target)
            }
            true
        }
    }

    private fun matchesDeleteSession(
        intent: PendingDeleteIntent,
        session: ChatSessionSnapshot,
    ): Boolean = session.roomId == intent.roomId &&
        currentPeerKey() == intent.recipientKey &&
        signingRoom(session) == intent.signingRoomId

    private fun deleteOperationKey(roomId: String, id: String): String = "$roomId\u0000$id"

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
        return if (removed?.isUnreadIncoming == true) {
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
            }
            throw cancelled
        } catch (_: Throwable) {
            rollbackReaction(session, id, emoji, reactionKey)
            false
        }
    }

    // Network readiness gates new actions. A disconnect must still allow us to
    // undo an optimistic write, without touching a reopened generation.
    private suspend fun rollbackLocked(
        session: ChatSessionSnapshot,
        id: String,
        transform: (ChatMessage) -> ChatMessage?,
    ): ChatMessage? {
        if (!ownsHistory(session)) {
            val room = session.roomId ?: return null
            if (room != roomId) history.rollbackInactive(room, id, transform)
            return null
        }
        val current = findMessageInSession(session, id) ?: return null
        val updated = transform(current) ?: return current
        return updated.takeIf { applyRecordUpdateLocked(session, updated, localRepair = true) }
    }

    private suspend fun rollbackReaction(session: ChatSessionSnapshot, id: String, emoji: String, key: String) {
        stateMutex.withLock {
            if (ownsHistory(session)) inbox.forgetLocalReaction(id, emoji)
            rollbackLocked(session, id) { current ->
                if (key !in current.reactionKeys) return@rollbackLocked null
                val count = current.reactions[emoji] ?: return@rollbackLocked null
                val reactions = current.reactions.toMutableMap()
                if (count <= 1) reactions.remove(emoji) else reactions[emoji] = count - 1
                current.copy(reactions = reactions, reactionKeys = current.reactionKeys - key)
            }
        }
    }

    private suspend fun restoreEditedMessage(session: ChatSessionSnapshot, id: String, attemptedText: String, previousText: String) {
        stateMutex.withLock {
            rollbackLocked(session, id) { current ->
                current.takeIf { it.isMine && it.text == attemptedText }?.copy(text = previousText)
            }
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
        recipient: String?,
    ): ChatMessage {
        if (message.recipientKey != null || recipient == null) return message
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
        rollbackLocked(session, id) { current ->
            current.takeIf { it.isMine && it.status == MessageStatus.Sending }?.copy(status = MessageStatus.Failed)
        }?.status
    }

    private suspend fun markFailedAfterCancellation(session: ChatSessionSnapshot, id: String) {
        withContext(NonCancellable) {
            failSendIfInFlight(session, id)
        }
    }

    private fun ensureCurrentSession(session: ChatSessionSnapshot) {
        if (!isCurrentSession(session)) throw StaleChatSessionException()
    }

    private fun validReplyTo(replyTo: String?): Boolean = replyTo == null ||
        (replyTo.isNotBlank() && replyTo.length <= ChatInbox.MAX_ID_CHARS)

    private fun append(message: ChatMessage) {
        if (message.isMine) inbox.rememberOwn(message.id)
        if (message.isUnreadIncoming) latestReceivedId = message.id
        setRecentForNotifications(recentForNotifications.value + message)
        _totalCount.value += 1
        if (_hasNewer.value) return
        val withMessage = _messages.value + message
        if (store?.pagedStoreOrNull != null && withMessage.size > HISTORY_WINDOW_SIZE) {
            oldestCursor = null
            _hasOlder.value = true
            _messages.value = withMessage.takeLast(HISTORY_WINDOW_SIZE)
        } else {
            _messages.value = withMessage
        }
    }

    private fun setRecentForNotifications(messages: List<ChatMessage>) {
        val tail = messages.asReversed().asSequence().filterNot { it.isSystem }.take(5).toList().asReversed()
        val latestIncoming = messages.lastOrNull { !it.isMine && !it.isSystem }
        recentForNotifications.value = if (latestIncoming != null && latestIncoming !in tail) listOf(latestIncoming) + tail else tail
    }

    private fun updateRecentForNotifications(upserts: List<ChatMessage>, deletes: Set<String>, markAllRead: Boolean) {
        if (upserts.isEmpty() && deletes.isEmpty() && !markAllRead) return
        val updated = upserts.associateBy { it.id }
        recentForNotifications.update { recent ->
            recent.filterNot { it.id in deletes }.map { message ->
                val replacement = updated[message.id] ?: message
                if (markAllRead && replacement.isUnreadIncoming && !replacement.hasIncompleteImage) {
                    replacement.copy(status = MessageStatus.Read)
                } else {
                    replacement
                }
            }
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
        internal const val HISTORY_WINDOW_SIZE = HISTORY_PAGE_SIZE * 3
        const val MAX_TEXT_CHARS = 4_096

        /**
         * Дедуп-множества ограничены независимо от сохранённой истории.
         * Повторное сообщение проверяется также по `_messages`, чтобы старый
         * id не появлялся второй раз после вытеснения из множества seen.
         */
        private const val MAX_TRACKED_IDS = 4_096

        const val PERSIST_DEBOUNCE_MS = 3_000L

        // Keep accepting legacy 40 KB chunks; new sends and retries use smaller frames.
        const val IMAGE_CHUNK_BYTES = 40_000
        const val IMAGE_SEND_CHUNK_BYTES = 8_000
        private const val RECOVERY_SCAN_PAGE_SIZE = 50
        const val MAX_PENDING_IMAGES = 8
        const val MAX_REACTION_KEYS = 64
        const val MAX_IMAGE_BASE64 = 240_000
        const val TYPING_SEND_INTERVAL_MS = 2_000L
        const val TYPING_STOP_MS = 3_000L
    }
}
