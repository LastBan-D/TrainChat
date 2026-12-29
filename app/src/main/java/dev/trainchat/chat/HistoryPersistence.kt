package dev.trainchat.chat

import androidx.annotation.VisibleForTesting
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.model.isUnreadIncoming
import dev.trainchat.util.bestEffort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Владелец состояния комнаты и поколений истории.
 *
 * Дисковые операции, их мьютекс, номер поколения и флаги загрузки живут здесь;
 * [ChatRepository] отвечает за сообщения в памяти и отдаёт сюда колбэки
 * [Host]. Порядок «сохранить старую комнату → сменить поколение → очистить
 * память → загрузить новую» сохраняется целиком внутри этого класса.
 */
internal const val HISTORY_PAGE_SIZE = 50

@OptIn(FlowPreview::class)
@Suppress("TooManyFunctions", "LargeClass")
internal class HistoryPersistence(
    private val store: MessageStore?,
    private val scope: CoroutineScope,
    private val messages: StateFlow<List<ChatMessage>>,
    private val storageDispatcher: CoroutineDispatcher,
    private val isConnected: () -> Boolean,
    private val expectedRoom: (() -> String?)?,
    private val persistDebounceMs: Long,
    private val host: Host,
    /** Test seam: suspends activation after the page read and before publication. */
    @get:VisibleForTesting
    internal val activationGate: (suspend () -> Unit)? = null,
) {
    /** Мост к памяти чата: сообщения, бейджи и дедуп-множества живут в репозитории. */
    internal interface Host {
        /** Комната сменилась: привязать подписи к ней и очистить состояние памяти. */
        fun onRoomSwitched(room: String)

        /** Слить загруженные сообщения с пришедшими за время чтения; вернуть итог. */
        fun onHistoryLoaded(loaded: List<ChatMessage>): List<ChatMessage>

        /** Первая страница хранилища с курсором и счётчиками всей комнаты. */
        fun onPagedHistoryLoaded(
            loaded: List<ChatMessage>,
            oldestCursor: Long?,
            hasOlder: Boolean,
            totalCount: Int,
            unreadCount: Int,
        ): List<ChatMessage>

        /** Чтение не удалось: запись запрещена до следующей смены комнаты. */
        fun onLoadError(room: String)

        /** Очистка истории: сбросить сообщения, бейджи, печать и дедуп. */
        fun onHistoryCleared()

        /**
         * Runs [block] under the repository's state lock. Chat mutations hold this lock across
         * persistence; room switching and page publication use it to stay serialized with them.
         * Lock order is always state lock before the history/storage mutex.
         */
        suspend fun <T> withStateLock(block: suspend () -> T): T

        /**
         * Called while the state lock is held after a pending flush or a deferred
         * migration publication committed history; in-flight older-page reads must
         * be discarded.
         */
        fun onHistoryRevisionChanged() {}

        /** Current repository history revision; read while [withStateLock] is held. */
        fun currentHistoryRevision(): Long = 0L
    }

    private val _issue = MutableStateFlow<HistoryIssue?>(null)
    fun reportReadFailure(room: String, expectedGeneration: Int) {
        if (roomId != room || generation != expectedGeneration) return
        DiagnosticsLog.add("история: не удалось прочитать запись или очередь отправки")
        if (!roomLoaded) _issue.compareAndSet(null, HistoryIssue.Read)
    }

    val issue: StateFlow<HistoryIssue?> = _issue.asStateFlow()

    private val _room = MutableStateFlow<String?>(null)
    val room: StateFlow<String?> = _room.asStateFlow()
    private val roomId: String? get() = _room.value

    /** Файл истории трогаем строго последовательно: load / save / clear. */
    val mutex = Mutex()

    /** Переключения комнаты сериализованы: у функции есть точки приостановки. */
    private val switchMutex = Mutex()

    private var persistJob: Job? = null
    private var loadJob: Job? = null

    /**
     * Удаление файла истории, запущенное [clear].
     *
     * Записи обязаны дождаться его завершения: иначе очистка на диске,
     * поставленная в очередь раньше, но выполнившаяся позже, стирала бы уже
     * сохранённые новые сообщения (флак `clear keeps the room writable`).
     * Поле пишется на Main, читается из IO-корутин — нужна видимость.
     */
    @Volatile
    private var storeClearJob: Job? = null

    /**
     * Пока идёт загрузка истории новой комнаты, не пишем в файл: иначе
     * очистка при переключении успела бы затереть историю раньше загрузки.
     */
    @Volatile
    private var suppressPersist = false

    /** Поколение истории: очистка/смена комнаты отменяет устаревшую загрузку. */
    @Volatile
    var generation = 0
        private set

    /**
     * Пока комната не установила соединение, её файл трогать нельзя: чужой QR
     * или неудачный join не должен создавать/перезаписывать историю комнаты.
     */
    @Volatile
    private var roomLoaded = false

    /**
     * Комната уже была активирована в этом процессе. Позволяет писать
     * историю, даже если повторная загрузка ещё идёт (roomLoaded временно
     * false), и при этом не трогать файл чужой комнаты, к которой не было
     * ни одного успешного activateRoom.
     */
    @Volatile
    private var roomActive = false

    /** Чтение истории текущей комнаты не удалось: запись запрещена. */
    @Volatile
    private var loadFailed = false

    /** Принятые изменения хранятся отдельными ожидающими записями до слияния со снимком. */
    @Volatile
    private var pendingActive = false

    /** A legacy snapshot is kept intact until its bounded migration succeeds. */
    @Volatile
    private var migrationPending = false

    fun isPendingMode(): Boolean = loadFailed || pendingActive

    /**
     * Сохранить ожидающие записи до того, как изменение будет показано
     * пользователю или подтверждено собеседнику. false — запись не удалась
     * либо сессия уже устарела.
     *
     * Full snapshots from concurrent commits are merged by message id with existing pending
     * records, tombstones and the mark-all-read flag so an older in-flight snapshot cannot drop
     * another accepted mutation.
     */
    suspend fun persistPending(
        room: String,
        generation: Int,
        snapshot: List<ChatMessage>,
        deletes: Set<String> = emptySet(),
        markAllRead: Boolean = false,
        revivedIds: Set<String> = emptySet(),
        markReadIds: Set<String>? = null,
        upserts: List<ChatMessage> = emptyList(),
        requirePending: Boolean = false,
    ): Boolean {
        // A concurrent flush can close the overlay before we even enter this
        // method. A committing writer must then retry against the paged store.
        if (!isPendingMode()) return !requirePending
        val messageStore = store ?: return true
        return withContext(storageDispatcher) {
            mutex.withLock {
                persistPendingLocked(
                    messageStore = messageStore,
                    room = room,
                    generation = generation,
                    snapshot = snapshot,
                    deletes = deletes,
                    markAllRead = markAllRead,
                    revivedIds = revivedIds,
                    markReadIds = markReadIds,
                    upserts = upserts,
                )
            }
        }
    }

    private fun persistPendingLocked(
        messageStore: MessageStore,
        room: String,
        generation: Int,
        snapshot: List<ChatMessage>,
        deletes: Set<String> = emptySet(),
        markAllRead: Boolean = false,
        revivedIds: Set<String> = emptySet(),
        markReadIds: Set<String>? = null,
        upserts: List<ChatMessage> = emptyList(),
    ): Boolean {
        if (generation != this.generation || roomId != room || !isPendingMode()) return false
        val existingRaw = loadPendingSafe(messageStore, room) ?: return false
        // A legacy room-wide overlay (markAllRead with readIds == null) covered
        // exactly the records it contained at that moment. Freeze that boundary
        // as explicit ids before merging newer records: later messages must stay
        // unread, otherwise flushing the overlay would mark them Read forever.
        val existing = if (existingRaw.markAllRead && existingRaw.readIds == null) {
            existingRaw.copy(readIds = existingRaw.messages.mapTo(mutableSetOf()) { it.id })
        } else {
            existingRaw
        }
        val mergedDeleted = (existing.deletedIds + deletes) - revivedIds
        // A tombstoned id must never be re-inserted by an upsert (e.g. a retried
        // ChatMessageWire for a message already deleted in pending mode): rejecting
        // the append prevents a ghost row, a bogus unread increment and an ack.
        if (upserts.any { it.id in mergedDeleted }) return false
        val byId = LinkedHashMap<String, ChatMessage>()
        existing.messages.forEach { message -> byId[message.id] = message }
        val paged = messageStore.pagedStoreOrNull
        if (paged == null) {
            snapshot.forEach { message ->
                // Concurrent/late snapshots must not downgrade a stored Read or erase
                // an already completed photo attachment of the same record.
                byId[message.id] = mergeOverBase(byId[message.id], message)
            }
        }
        // Paged stores keep only a delta (upserts/deletes/read boundaries) in the
        // overlay: the window snapshot contains stored rows outside the page and
        // must not be copied into pending.messages. Explicit upserts are
        // authoritative over the overlay (a reaction rollback must be able to
        // remove a key), preserving only store-owned photo/Read fields.
        upserts.forEach { message ->
            val base = if (paged != null) paged.findById(room, message.id) else byId[message.id]
            byId[message.id] = mergeAuthoritativeOverStored(base, message)
        }
        mergedDeleted.forEach { id -> byId.remove(id) }
        val mergedReadIds = mergeReadIds(existing, markReadIds)
        val changes = PendingChanges(
            messages = byId.values.toList(),
            deletedIds = mergedDeleted,
            markAllRead = existing.markAllRead || markAllRead,
            readIds = mergedReadIds,
        )
        return savePendingSafe(messageStore, room, changes)
    }

    /**
     * A precise read boundary is a set of ids. A legacy overlay (`readIds == null` with
     * `markAllRead`) covered every pending record it contained, so when it meets a precise
     * mutation those existing ids are carried into the set to keep that behaviour.
     */
    private fun mergeReadIds(existing: PendingChanges, incoming: Set<String>?): Set<String>? {
        if (incoming == null) return existing.readIds
        val legacyIds = if (existing.markAllRead && existing.readIds == null) {
            existing.messages.mapTo(mutableSetOf()) { it.id }
        } else {
            emptySet()
        }
        return existing.readIds.orEmpty() + legacyIds + incoming
    }

    private fun savePendingSafe(store: MessageStore, room: String, changes: PendingChanges): Boolean = try {
        store.savePendingChanges(room, changes)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun loadPendingSafe(store: MessageStore, room: String): PendingChanges? = try {
        store.loadPendingChanges(room)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun clearPendingSafe(store: MessageStore, room: String): Boolean = try {
        store.clearPending(room)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun pendingHasChanges(pending: PendingChanges): Boolean = pending.messages.isNotEmpty() ||
        pending.deletedIds.isNotEmpty() ||
        pending.markAllRead ||
        !pending.readIds.isNullOrEmpty()

    private fun isIncoming(message: ChatMessage): Boolean = !message.isMine && !message.isSystem

    private fun markRead(message: ChatMessage): ChatMessage = if (isUnread(message) && !message.hasIncompleteImage) {
        message.copy(status = MessageStatus.Read)
    } else {
        message
    }

    /** Applies the pending overlay's read action to one pending record without touching newer ones. */
    private fun applyPendingRead(record: ChatMessage, pending: PendingChanges): ChatMessage {
        if (!isIncoming(record) || record.status == MessageStatus.Read) return record
        // Incomplete photo headers stay unread regardless of a room-wide read
        // action: the user has only seen the caption so far.
        if (record.hasIncompleteImage) return record
        val legacyRoomWide = pending.markAllRead && pending.readIds == null
        val markedById = pending.readIds?.contains(record.id) == true
        return if (legacyRoomWide || markedById) record.copy(status = MessageStatus.Read) else record
    }

    private fun preserveBaseRead(base: ChatMessage?, effective: ChatMessage): ChatMessage {
        val normalized = if (effective.hasIncompleteImage && effective.status == MessageStatus.Read) {
            effective.copy(status = MessageStatus.Delivered)
        } else {
            effective
        }
        if (base == null) return normalized
        if (!isIncoming(base) || base.status != MessageStatus.Read) return normalized
        // A base record that is itself incomplete must not leak Read onto the overlay.
        if (base.hasIncompleteImage) return normalized
        if (!isUnread(normalized)) return normalized
        return normalized.copy(status = MessageStatus.Read)
    }

    /**
     * Merges a pending/duplicate record over an existing base record:
     * keeps a completed attachment, monotonic read state and already counted
     * reaction keys when the incoming snapshot is a stale duplicate header.
     */
    internal fun mergeOverBase(base: ChatMessage?, incoming: ChatMessage): ChatMessage {
        if (base == null) return incoming
        var effective = incoming
        if (base.imageBase64 != null) {
            val baseIncomingPhoto = !base.isMine && !base.isSystem
            if (baseIncomingPhoto && effective.imageBase64 == null) {
                effective = effective.copy(imageBase64 = base.imageBase64, imagePending = false)
            }
        }
        if (base.reactions.isNotEmpty() || base.reactionKeys.isNotEmpty()) {
            val mergedReactions = LinkedHashMap<String, Int>()
            base.reactions.forEach { (emoji, count) -> mergedReactions[emoji] = count }
            effective.reactions.forEach { (emoji, count) ->
                mergedReactions[emoji] = maxOf(mergedReactions[emoji] ?: 0, count)
            }
            val mergedKeys = (base.reactionKeys + effective.reactionKeys).distinct()
            effective = effective.copy(reactions = mergedReactions, reactionKeys = mergedKeys)
        }
        return preserveBaseRead(base, effective)
    }

    /**
     * Applies an explicit overlay upsert over the stored/previous record: the upsert owns
     * editable fields and reactions (so a rolled-back reaction disappears), while a completed
     * photo attachment and monotonic incoming Read state from the base are preserved.
     */
    private fun mergeAuthoritativeOverStored(base: ChatMessage?, incoming: ChatMessage): ChatMessage {
        if (base == null) return incoming
        var effective = incoming
        if (base.imageBase64 != null) {
            val baseIncomingPhoto = !base.isMine && !base.isSystem
            if (baseIncomingPhoto && effective.imageBase64 == null) {
                effective = effective.copy(imageBase64 = base.imageBase64, imagePending = false)
            }
        }
        return preserveBaseRead(base, effective)
    }

    private fun effectivePendingMessages(pending: PendingChanges): List<ChatMessage> = pending.messages
        .filterNot { it.id in pending.deletedIds }
        .map { record -> applyPendingRead(record, pending) }

    private fun mergePending(
        base: List<ChatMessage>,
        pending: PendingChanges,
        storedOutsidePage: Map<String, ChatMessage?> = emptyMap(),
    ): List<ChatMessage> {
        val kept = base.filterNot { it.id in pending.deletedIds }
        val adjusted = if (pending.markAllRead) kept.map(::markRead) else kept
        if (pending.messages.isEmpty()) return adjusted
        val merged = adjusted.toMutableList()
        val positions = merged.withIndex().associate { (index, message) -> message.id to index }.toMutableMap()
        pending.messages.forEach { record ->
            if (record.id in pending.deletedIds) return@forEach
            val index = positions[record.id]
            val existing = index?.let { merged[it] }
            // A read receipt for an incoming record is monotonic; a stale pending snapshot or
            // a room-wide read action may not turn it back into an unread row. A duplicate
            // header also keeps the base image and reaction counters.
            val effective = mergeOverBase(existing, applyPendingRead(record, pending))
            if (index != null) {
                merged[index] = effective
            } else if (storedOutsidePage[effective.id] != null) {
                // Existing stored row outside the newest page: keep chronological
                // order instead of appending an old row after new messages. The
                // overlay is applied when loadOlder reads that page.
            } else {
                positions[effective.id] = merged.size
                merged += effective
            }
        }
        return merged
    }

    /** Pending overlay state for one record: upsert or tombstone (never both). */
    internal data class PendingRecordState(val message: ChatMessage?, val deleted: Boolean)

    suspend fun wasDiscarded(room: String, generationAtRequest: Int, id: String): Boolean? {
        val messageStore = store ?: return false
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            if (generationAtRequest != generation || roomId != room) return@withContext false
            if (isPendingMode() && loadPendingSafe(messageStore, room)?.deletedIds?.contains(id) == true) {
                // The overlay still owns this deletion; defer acknowledgement until the merge commits.
                return@withContext null
            }
            messageStore.wasDiscarded(room, id)
        }
    }

    /** Pending overlay record/tombstone for a record outside the loaded window. */
    suspend fun findPendingRecord(room: String, generationAtRequest: Int, id: String): PendingRecordState? {
        if (generationAtRequest != generation || roomId != room || !isPendingMode()) return null
        val messageStore = store ?: return null
        // Do not wait for the history mutex here: during activation it is held
        // across the storage read, and an inbound duplicate must still be acked.
        return withContext(storageDispatcher) {
            val pending = loadPendingSafe(messageStore, room) ?: return@withContext PendingRecordState(null, false)
            PendingRecordState(
                message = pending.messages.firstOrNull { it.id == id },
                deleted = id in pending.deletedIds,
            )
        }
    }

    /** Caller holds the state lock, preventing another room switch during rollback. */
    suspend fun rollbackInactive(room: String, id: String, transform: (ChatMessage) -> ChatMessage?) {
        val source = store ?: return
        withContext(storageDispatcher) {
            mutex.withLock {
                val pending = loadPendingSafe(source, room) ?: return@withLock
                if (id in pending.deletedIds) return@withLock
                val overlay = pending.messages.firstOrNull { it.id == id }
                if (overlay != null) {
                    val updated = transform(overlay) ?: return@withLock
                    savePendingSafe(source, room, pending.copy(messages = pending.messages.map { if (it.id == id) updated else it }))
                    return@withLock
                }
                val paged = source.pagedStoreOrNull
                if (paged != null) {
                    val current = paged.findById(room, id) ?: return@withLock
                    val updated = transform(current) ?: return@withLock
                    saveRecords(paged, room, listOf(updated))
                } else {
                    val loaded = read(source, room) as? HistoryLoad.Loaded ?: return@withLock
                    val current = loaded.messages.firstOrNull { it.id == id } ?: return@withLock
                    val updated = transform(current) ?: return@withLock
                    save(source, room, loaded.messages.map { if (it.id == id) updated else it })
                }
            }
        }
    }

    /**
     * Removes [id] from the persisted history of [room] after a confirmed peer delete,
     * even if that room is no longer the current one (room switched while the transport
     * send was suspended). For paged rooms the overlay tombstone and the stored row are
     * updated under the history mutex; snapshot rooms rewrite their per-room snapshot.
     */
    suspend fun deleteFromInactiveRoom(room: String, id: String): Boolean {
        val messageStore = store ?: return true
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                val paged = messageStore.pagedStoreOrNull
                if (paged != null) {
                    val pending = loadPendingSafe(messageStore, room) ?: return@withLock false
                    if (pendingHasChanges(pending)) {
                        val updated = pending.copy(
                            messages = pending.messages.filterNot { it.id == id },
                            deletedIds = pending.deletedIds + id,
                        )
                        val overlaySaved = savePendingSafe(messageStore, room, updated)
                        // Best effort immediate store removal; the tombstone keeps the
                        // deletion durable if the store is temporarily unavailable.
                        deleteRecords(paged, room, setOf(id))
                        return@withLock overlaySaved
                    }
                    if (deleteRecords(paged, room, setOf(id))) return@withLock true
                    return@withLock savePendingSafe(
                        messageStore,
                        room,
                        PendingChanges(deletedIds = setOf(id)),
                    )
                }
                val pending = loadPendingSafe(messageStore, room)
                if (pending == null) return@withLock false
                if (pendingHasChanges(pending)) {
                    val cleaned = pending.copy(
                        messages = pending.messages.filterNot { it.id == id },
                        deletedIds = pending.deletedIds + id,
                    )
                    if (!savePendingSafe(messageStore, room, cleaned)) return@withLock false
                    // Also remove an already persisted snapshot row when readable;
                    // the tombstone keeps the deletion durable until activation.
                    val outcome = read(messageStore, room)
                    if (outcome is HistoryLoad.Loaded && outcome.messages.any { it.id == id }) {
                        save(messageStore, room, outcome.messages.filterNot { it.id == id })
                    }
                    return@withLock true
                }
                when (val outcome = read(messageStore, room)) {
                    is HistoryLoad.Loaded -> {
                        if (outcome.messages.none { it.id == id }) {
                            true
                        } else {
                            save(messageStore, room, outcome.messages.filterNot { it.id == id })
                        }
                    }
                    HistoryLoad.Empty -> true
                    else -> false
                }
            }
        }
    }

    /** Commits a bounded repository mutation under the history/clear lock. */
    suspend fun commitPaged(
        room: String,
        generationAtRequest: Int,
        upserts: List<ChatMessage>,
        deletes: Set<String>,
        localRepair: Boolean = false,
    ): Boolean {
        val paged = store?.pagedStoreOrNull ?: return true
        if (generationAtRequest != generation || roomId != room) return false
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock false
                if ((!localRepair && !isReady(room)) || !mayPersistHistory()) return@withLock false
                var saved = upserts.isEmpty() || saveRecords(paged, room, upserts)
                if (saved && deletes.isNotEmpty()) saved = deleteRecords(paged, room, deletes)
                saved
            }
        }
    }

    /** Marks only the given records read (e.g. excluding incomplete photos). */
    suspend fun markReadPaged(room: String, generationAtRequest: Int, ids: Set<String>): Boolean {
        val paged = store?.pagedStoreOrNull ?: return false
        if (generationAtRequest != generation || roomId != room) return false
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock false
                if (!isReady(room) || !mayPersistHistory()) return@withLock false
                markReadRecords(paged, room, ids)
            }
        }
    }

    /** Marks the whole room read under the history/clear lock. */
    suspend fun markAllReadPaged(room: String, generationAtRequest: Int): Boolean {
        val paged = store?.pagedStoreOrNull ?: return false
        if (generationAtRequest != generation || roomId != room) return false
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock false
                if (!isReady(room) || !mayPersistHistory()) return@withLock false
                markAllReadRecords(paged, room)
            }
        }
    }

    fun start() {
        if (store?.pagedStoreOrNull != null) return
        store?.let { messageStore ->
            persistJob = scope.launch(storageDispatcher) {
                messages
                    .debounce(persistDebounceMs)
                    .collect { snapshot ->
                        // Без комнаты сохранять некуда: история не должна
                        // всплывать в следующей комнате.
                        val room = roomId ?: return@collect
                        if (!mayPersistHistory()) return@collect
                        // Записывать можно только после успешной активации.
                        // Для уже активной комнаты запись допускается и во
                        // время перезагрузки её отдельного файла.
                        if (!roomLoaded && !roomActive) return@collect
                        val generation = generation

                        // Пустой снапшот может прийти из switchRoom — это
                        // очистка состояния в памяти, а не команда удалить
                        // сохранённую историю этой комнаты.
                        if (snapshot.isEmpty()) {
                            val outcome = mutex.withLock { read(messageStore, room) }
                            if (outcome !is HistoryLoad.Loaded) return@collect
                        }

                        // Сначала завершаем очистку диска: иначе она может
                        // выполниться после этой записи и стереть историю.
                        storeClearJob?.join()
                        bestEffort {
                            mutex.withLock {
                                // Пока снапшот ждал debounce, комнату могли
                                // сменить, а историю — очистить: чужое или
                                // устаревшее состояние под новым id не пишем.
                                if (generation != this@HistoryPersistence.generation) return@withLock
                                if (roomId != room || !mayPersistHistory()) return@withLock
                                if (snapshot != messages.value) return@withLock
                                persistSnapshot(messageStore, room, snapshot)
                            }
                        }
                    }
            }
        }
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
        // Между снапшотом и переключением есть точки приостановки (запись в IO),
        // поэтому две одновременные смены комнаты не должны перемешиваться.
        switchMutex.withLock {
            val room = newRoomId.trim()
            if (room.isEmpty()) return@withLock
            if (room == roomId) {
                _issue.compareAndSet(HistoryIssue.Switch, HistoryIssue.Save)
                return@withLock
            }

            loadJob?.join()
            val previousGeneration = generation
            val wasSuppressed = suppressPersist
            if (store != null) suppressPersist = true
            var switched = false
            try {
                storeClearJob?.join()
                if (_issue.value == HistoryIssue.Clear) return@withLock
                val oldRoom = roomId
                switched = if (store != null && oldRoom != null && hasActiveHistory()) {
                    if (store.pagedStoreOrNull != null) {
                        switchPagedRoomLocked(oldRoom, room, previousGeneration)
                    } else {
                        saveSnapshotAndSwitch(store, oldRoom, room, previousGeneration)
                    }
                } else {
                    commitSwitchUnderStateLock(oldRoom, room, previousGeneration)
                }
            } finally {
                if (!switched && generation == previousGeneration) suppressPersist = wasSuppressed
            }
            if (!switched) return@withLock

            // Комната уже в Connected, а повторного события status может не
            // быть. Не загружаем историю «в пустоту» — только при связи.
            if (isConnected()) activateRoom()
        }
    }

    /** Paged mutations commit before publishing, so an atomic state pause is enough. */
    private suspend fun switchPagedRoomLocked(oldRoom: String?, newRoom: String, expectedGeneration: Int): Boolean = host.withStateLock {
        if (generation != expectedGeneration || roomId != oldRoom) return@withStateLock false
        if (_issue.value == HistoryIssue.Clear) return@withStateLock false
        commitRoomSwitchLocked(newRoom)
        true
    }

    /**
     * Snapshot stores keep accepting messages while an old-room save is in I/O. The state lock
     * is never held across storage: it is taken to read/compare a snapshot and to commit the
     * switch atomically with the matching window. A message accepted during I/O causes another
     * pass so it is saved to the old room as well.
     */
    @Suppress("ReturnCount", "LoopWithTooManyJumpStatements", "CyclomaticComplexMethod")
    private suspend fun saveSnapshotAndSwitch(
        store: MessageStore,
        oldRoom: String?,
        newRoom: String,
        expectedGeneration: Int,
    ): Boolean {
        while (true) {
            storeClearJob?.join()
            if (_issue.value == HistoryIssue.Clear) return false
            val snapshot = host.withStateLock {
                if (generation != expectedGeneration || roomId != oldRoom) return@withStateLock null
                if (_issue.value == HistoryIssue.Clear) return@withStateLock null
                messages.value
            } ?: return false
            if (snapshot.isEmpty()) {
                return commitSwitchUnderStateLock(oldRoom, newRoom, expectedGeneration)
            }
            val saved = withContext(storageDispatcher) {
                mutex.withLock {
                    if (expectedGeneration != generation || oldRoom != roomId) return@withLock false
                    save(store, oldRoom.orEmpty(), snapshot).also { ok ->
                        if (ok && pendingActive) {
                            if (clearPendingSafe(store, oldRoom.orEmpty())) {
                                pendingActive = false
                            }
                        }
                    }
                }
            }
            if (expectedGeneration != generation || oldRoom != roomId) {
                // An explicit clear overtook the write: wait for it like the old
                // loop did so cancellation and the later flush stay ordered.
                storeClearJob?.join()
                return false
            }
            if (!saved) {
                host.withStateLock {
                    if (generation == expectedGeneration && roomId == oldRoom && _issue.value != HistoryIssue.Clear) {
                        _issue.value = HistoryIssue.Switch
                    }
                }
                return false
            }
            val unchanged = host.withStateLock {
                if (generation != expectedGeneration || roomId != oldRoom) return@withStateLock false
                if (messages.value != snapshot) return@withStateLock false
                if (_issue.value == HistoryIssue.Clear) return@withStateLock false
                commitRoomSwitchLocked(newRoom)
                true
            }
            if (unchanged) {
                // Distinguish "committed" from "window changed and loop again" by checking the room.
                if (roomId == newRoom && generation == expectedGeneration + 1) return true
                if (generation != expectedGeneration) return roomId == newRoom
                continue
            }
            if (generation != expectedGeneration || roomId != oldRoom) {
                storeClearJob?.join()
                return false
            }
            if (_issue.value == HistoryIssue.Clear) return false
        }
    }

    /** Runs the state transition under the state lock, refusing a stale or clearing room. */
    private suspend fun commitSwitchUnderStateLock(
        oldRoom: String?,
        newRoom: String,
        expectedGeneration: Int,
    ): Boolean = host.withStateLock {
        if (generation != expectedGeneration || roomId != oldRoom) return@withStateLock false
        if (_issue.value == HistoryIssue.Clear) return@withStateLock false
        commitRoomSwitchLocked(newRoom)
        true
    }

    /** Caller must hold the state lock; publishes window, room and generation as one transition. */
    private fun commitRoomSwitchLocked(newRoom: String) {
        generation += 1
        suppressPersist = store != null
        roomLoaded = false
        roomActive = false
        loadFailed = false
        pendingActive = false
        migrationPending = false
        loadJob?.cancel()
        loadJob = null
        // Подписи привязаны к комнате: транспорт проверяет их тем же id.
        host.onRoomSwitched(newRoom)
        _room.value = newRoom
        _issue.value = null
    }

    private fun hasActiveHistory(): Boolean = (roomLoaded || roomActive) && !loadFailed

    private fun mayPersistHistory(): Boolean = !suppressPersist &&
        !loadFailed &&
        _issue.value != HistoryIssue.Clear

    /** Готовность принимать сообщения: смена комнаты или чужой id блокируют чат. */
    fun isReady(room: String? = roomId): Boolean {
        val expected = expectedRoom
        if (room == null && expected != null) return false
        return _issue.value != HistoryIssue.Switch && (expected == null || expected() == room)
    }

    private fun persistSnapshot(store: MessageStore, room: String, snapshot: List<ChatMessage>) {
        if (store.pagedStoreOrNull != null && !migrationPending) return
        if (save(store, room, snapshot)) {
            migrationPending = false
            if (pendingActive) {
                if (!clearPendingSafe(store, room)) {
                    _issue.value = HistoryIssue.Save
                    return
                }
                pendingActive = false
            }
            _issue.compareAndSet(HistoryIssue.Save, null)
        } else {
            if (pendingActive) {
                _issue.value = HistoryIssue.Save
            } else {
                _issue.compareAndSet(null, HistoryIssue.Save)
            }
        }
    }

    /**
     * Комната установила соединение — теперь можно прочитать её историю.
     * Вызывается из appGraph при `ConnectionStatus.Connected`.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun activateRoom() {
        val messageStore = store ?: return
        val room = roomId ?: return
        if (roomLoaded || !isReady() || _issue.value == HistoryIssue.Clear) return
        roomActive = true
        suppressPersist = true
        // Активация paged-комнаты — в pending-режиме: входящие записи окна загрузки
        // идут в overlay и не теряются из-за ещё подавленной обычной записи.
        // Snapshot-сторам overlay может быть не поддержан (savePending=false),
        // у них старая ветка записи в окно с последующим слиянием.
        pendingActive = messageStore.pagedStoreOrNull != null

        val generation = generation
        loadJob?.cancel()
        loadJob = scope.launch(storageDispatcher) {
            storeClearJob?.join()
            val paged = messageStore.pagedStoreOrNull
            val outcome = mutex.withLock {
                if (paged != null) readPage(paged, room, HISTORY_PAGE_SIZE) else read(messageStore, room)
            }
            activationGate?.invoke()
            val loadedOutcome = outcome as? HistoryLoad.Loaded
            val loaded = loadedOutcome?.messages.orEmpty()

            // Publication is serialized with repository mutations (stateMutex):
            // a mutation that observed pending mode must finish its overlay write
            // before activation can publish and flip pendingActive back to false.
            val merged = withContext(Dispatchers.Main.immediate) {
                host.withStateLock {
                    if (generation != this@HistoryPersistence.generation || roomId != room) return@withStateLock null
                    // Re-read the fresh overlay under the state lock and the history
                    // mutex: concurrent commits that observed pending mode have already
                    // finished writing it, and post-publication settle uses the same
                    // mutex so this publication cannot publish a stale overlay.
                    val prepared = withContext(storageDispatcher) {
                        mutex.withLock { prepareActivation(messageStore, paged, room, outcome) }
                    }
                    if (generation != this@HistoryPersistence.generation || roomId != room) return@withStateLock null
                    val freshPending = prepared.pending
                    if (outcome is HistoryLoad.Error || outcome is HistoryLoad.Unsupported || freshPending == null) {
                        loadFailed = true
                        _issue.value = HistoryIssue.Read
                        roomActive = false
                        suppressPersist = false
                        pendingActive = true
                        val visible = host.onHistoryLoaded(freshPending?.messages.orEmpty())
                        host.onLoadError(room)
                        return@withStateLock visible
                    }
                    if (paged != null) {
                        val publication = prepared.publication ?: return@withStateLock null
                        host.onPagedHistoryLoaded(
                            loaded = publication.messages,
                            oldestCursor = publication.oldestCursor,
                            hasOlder = publication.hasOlder,
                            totalCount = publication.totalCount,
                            unreadCount = publication.unreadCount,
                        )
                        roomLoaded = true
                        loadFailed = false
                        migrationPending = loadedOutcome?.migrationPending == true
                        // При migrationPending хранилище обязано отклонять записи до
                        // миграции, поэтому pending включаем только при реальных
                        // изменениях overlay. Обычная комната остаётся в pending до
                        // пост-публикационной сверки, чтобы не потерять мутацию окна.
                        pendingActive = if (migrationPending) {
                            pendingHasChanges(freshPending)
                        } else {
                            pendingHasChanges(freshPending) || pendingActive
                        }
                        _issue.compareAndSet(HistoryIssue.Read, null)
                        if (migrationPending) {
                            _issue.compareAndSet(null, HistoryIssue.Save)
                        }
                        suppressPersist = false
                        publication.messages
                    } else {
                        val snapshotMerged = prepared.snapshotMerged ?: mergePending(loaded, freshPending)
                        // onHistoryLoaded merges the still-in-memory window (messages
                        // accepted during activation) and returns the actual published list.
                        val visible = host.onHistoryLoaded(snapshotMerged)
                        roomLoaded = true
                        loadFailed = false
                        migrationPending = loadedOutcome?.migrationPending == true
                        pendingActive = pendingHasChanges(freshPending) || (pendingActive && !migrationPending)
                        _issue.compareAndSet(HistoryIssue.Read, null)
                        if (migrationPending) {
                            _issue.compareAndSet(null, HistoryIssue.Save)
                        }
                        suppressPersist = false
                        visible
                    }
                }
            }

            if (merged == null) return@launch
            if (paged != null) {
                storeClearJob?.join()
                bestEffort {
                    withContext(Dispatchers.Main.immediate) {
                        val expectedRevision = host.withStateLock {
                            if (generation != this@HistoryPersistence.generation ||
                                roomId != room ||
                                !mayPersistHistory()
                            ) {
                                null
                            } else {
                                host.currentHistoryRevision()
                            }
                        }
                        if (expectedRevision != null) {
                            settlePagedPending(paged, messageStore, room, generation, expectedRevision)
                        }
                    }
                }
                return@launch
            }
            storeClearJob?.join()
            bestEffort {
                withContext(Dispatchers.Main.immediate) {
                    host.withStateLock {
                        if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) {
                            return@withStateLock
                        }
                        withContext(storageDispatcher) {
                            mutex.withLock {
                                if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) {
                                    return@withLock
                                }
                                val freshPending = loadPendingSafe(messageStore, room)
                                val effectiveHasPending = freshPending?.let { pendingHasChanges(it) } ?: true
                                if (!effectiveHasPending && (merged.isEmpty() || merged == loaded)) {
                                    pendingActive = false
                                    return@withLock
                                }
                                if (merged != messages.value) return@withLock
                                if (pendingActive) {
                                    if (save(messageStore, room, merged)) {
                                        if (clearPendingSafe(messageStore, room)) {
                                            pendingActive = false
                                            _issue.compareAndSet(HistoryIssue.Save, null)
                                        } else {
                                            pendingActive = true
                                            _issue.value = HistoryIssue.Save
                                        }
                                    } else {
                                        pendingActive = true
                                        _issue.value = HistoryIssue.Save
                                    }
                                } else {
                                    persistSnapshot(messageStore, room, merged)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private data class PreparedActivation(
        val pending: PendingChanges?,
        val publication: PagedPublication? = null,
        val snapshotMerged: List<ChatMessage>? = null,
    )

    private data class PagedPublication(
        val messages: List<ChatMessage>,
        val oldestCursor: Long?,
        val hasOlder: Boolean,
        val totalCount: Int,
        val unreadCount: Int,
    )

    /** Runs on the storage dispatcher while the state lock is held. */
    private fun prepareActivation(
        messageStore: MessageStore,
        paged: PagedMessageStore?,
        room: String,
        outcome: HistoryLoad,
    ): PreparedActivation {
        val pending = loadPendingSafe(messageStore, room) ?: return PreparedActivation(null)
        if (outcome is HistoryLoad.Error || outcome is HistoryLoad.Unsupported) {
            return PreparedActivation(pending)
        }
        val loadedOutcome = outcome as? HistoryLoad.Loaded
        val loaded = loadedOutcome?.messages.orEmpty()
        if (paged == null) {
            return PreparedActivation(pending, snapshotMerged = mergePending(loaded, pending))
        }
        val extraBases = lookupPendingBases(paged, room, loaded, pending)
        val publication = buildPagedPublication(paged, room, loadedOutcome, loaded, pending, extraBases)
        return PreparedActivation(pending, publication = publication)
    }

    private fun lookupPendingBases(
        paged: PagedMessageStore,
        room: String,
        loaded: List<ChatMessage>,
        pending: PendingChanges,
    ): Map<String, ChatMessage?> {
        val loadedIds = loaded.mapTo(HashSet()) { it.id }
        val ids = (pending.messages.map { it.id } + pending.deletedIds)
            .filterNot { it in loadedIds }
            .toSet()
        return ids.associateWith { id -> paged.findById(room, id) }
    }

    private fun buildPagedPublication(
        paged: PagedMessageStore,
        room: String,
        loadedOutcome: HistoryLoad.Loaded?,
        loaded: List<ChatMessage>,
        pending: PendingChanges,
        extraBases: Map<String, ChatMessage?>,
    ): PagedPublication {
        val loadedById = loaded.associateBy { it.id }
        fun baseOf(id: String): ChatMessage? = loadedById[id] ?: extraBases[id]
        val messages = mergePending(loaded, pending, extraBases)
        val pendingNewCount = pending.messages.count { it.id !in pending.deletedIds && baseOf(it.id) == null }
        val deletedStoredCount = pending.deletedIds.count { baseOf(it) != null }
        val storedTotal = maxOf(loadedOutcome?.totalCount ?: loaded.size, loaded.size)
        val totalCount = maxOf(storedTotal - deletedStoredCount, 0) + pendingNewCount
        val storedIncomplete = if (pending.markAllRead) {
            storedIncompleteUnreadCount(
                paged = paged,
                room = room,
                loaded = loaded,
                oldestCursor = loadedOutcome?.oldestCursor,
                hasOlder = loadedOutcome?.hasOlder == true,
            )
        } else {
            null
        }
        val unread = mergedUnreadCount(
            storedUnread = loadedOutcome?.unreadCount ?: loadedCountUnread(loaded),
            loaded = loaded,
            pending = pending,
            baseLookup = { id -> baseOf(id) },
            storedIncompleteUnread = storedIncomplete,
        )
        return PagedPublication(
            messages = messages,
            oldestCursor = loadedOutcome?.oldestCursor,
            hasOlder = loadedOutcome?.hasOlder ?: false,
            totalCount = totalCount,
            unreadCount = unread,
        )
    }

    suspend fun loadOlderPage(
        room: String,
        generationAtRequest: Int,
        beforeCursor: Long?,
        limit: Int,
        anchorId: String? = null,
    ): HistoryLoad = readWindowPage(room, generationAtRequest) { paged, pending ->
        if (beforeCursor != null) {
            mergeWindowPage(paged, room, readOlder(paged, room, beforeCursor, limit), pending)
        } else if (anchorId == null) {
            HistoryLoad.Empty
        } else {
            val relative = paged.loadRelative(room, anchorId, limit, newer = false)
            val anchorIsPending = pending?.messages?.any { it.id == anchorId } == true && paged.findById(room, anchorId) == null
            if (relative !is HistoryLoad.Loaded && pending != null && anchorIsPending) {
                olderPendingPage(paged, room, anchorId, limit, pending)
            } else {
                mergeWindowPage(paged, room, relative, pending)
            }
        }
    }

    suspend fun loadNewerPage(
        room: String,
        generationAtRequest: Int,
        anchorId: String,
        limit: Int,
    ): HistoryLoad = readWindowPage(room, generationAtRequest) { paged, pending ->
        var after = anchorId
        var stored = paged.loadRelative(room, after, limit, newer = true)
        var merged = mergeWindowPage(paged, room, stored, pending)
        while (stored is HistoryLoad.Loaded && isEmptyWithNewerRows(merged)) {
            // Step over pages whose rows are all hidden by pending deletes.
            val next = stored.messages.lastOrNull()?.id
            if (next == null || next == after) return@readWindowPage HistoryLoad.Error
            after = next
            stored = paged.loadRelative(room, after, limit, newer = true)
            merged = mergeWindowPage(paged, room, stored, pending)
        }
        if (pending == null || (merged is HistoryLoad.Loaded && merged.hasNewer)) {
            merged
        } else {
            appendNewerPending(paged, room, after, limit, merged, pending)
        }
    }

    private fun isEmptyWithNewerRows(outcome: HistoryLoad): Boolean = outcome is HistoryLoad.Loaded &&
        outcome.hasNewer &&
        outcome.messages.isEmpty()

    suspend fun loadRecentPage(
        room: String,
        generationAtRequest: Int,
        limit: Int,
    ): HistoryLoad = readWindowPage(room, generationAtRequest) { paged, pending ->
        val outcome = readPage(paged, room, limit)
        if (pending == null) {
            outcome
        } else {
            val loaded = outcome as? HistoryLoad.Loaded
            val stored = loaded?.messages.orEmpty()
            val page = buildPagedPublication(paged, room, loaded, stored, pending, lookupPendingBases(paged, room, stored, pending))
            HistoryLoad.Loaded(
                messages = page.messages,
                migrationPending = true,
                oldestCursor = page.oldestCursor,
                hasOlder = page.hasOlder,
                totalCount = page.totalCount,
                unreadCount = page.unreadCount,
            )
        }
    }

    private suspend fun readWindowPage(
        room: String,
        generationAtRequest: Int,
        read: (PagedMessageStore, PendingChanges?) -> HistoryLoad,
    ): HistoryLoad {
        val messageStore = store ?: return HistoryLoad.Empty
        val paged = messageStore.pagedStoreOrNull ?: return HistoryLoad.Empty
        if (generationAtRequest != generation || roomId != room) return HistoryLoad.Empty
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock HistoryLoad.Empty
                val pending = if (isPendingMode()) {
                    loadPendingSafe(messageStore, room) ?: return@withLock HistoryLoad.Error
                } else {
                    null
                }
                read(paged, pending?.takeIf(::pendingHasChanges))
            }
        }
    }

    private fun mergeWindowPage(
        paged: PagedMessageStore,
        room: String,
        outcome: HistoryLoad,
        pending: PendingChanges?,
    ): HistoryLoad = if (outcome is HistoryLoad.Loaded && pending != null) {
        applyPendingToOlderPage(paged, room, outcome, pending)
    } else {
        outcome
    }

    private fun olderPendingPage(
        paged: PagedMessageStore,
        room: String,
        anchorId: String,
        limit: Int,
        pending: PendingChanges,
    ): HistoryLoad {
        val anchor = pending.messages.indexOfFirst { it.id == anchorId }
        if (anchor < 0) return HistoryLoad.Empty
        val pendingNew = pending.messages.subList(0, anchor).asReversed().asSequence()
            .filter { it.id !in pending.deletedIds && paged.findById(room, it.id) == null }
            .take(limit)
            .toList()
            .asReversed()
        if (pendingNew.size >= limit) {
            return HistoryLoad.Loaded(
                messages = pendingNew.takeLast(limit).map { applyPendingRead(it, pending) },
                migrationPending = true,
                hasOlder = true,
            )
        }
        val stored = readPage(paged, room, limit - pendingNew.size)
        if (stored != HistoryLoad.Empty && stored !is HistoryLoad.Loaded && pendingNew.isEmpty()) return stored
        val page = mergeWindowPage(paged, room, stored, pending) as? HistoryLoad.Loaded
        return HistoryLoad.Loaded(
            messages = page?.messages.orEmpty() + pendingNew.map { applyPendingRead(it, pending) },
            migrationPending = true,
            oldestCursor = page?.oldestCursor,
            hasOlder = page?.hasOlder == true,
            totalCount = page?.totalCount ?: pending.messages.size,
        )
    }

    private fun appendNewerPending(
        paged: PagedMessageStore,
        room: String,
        anchorId: String,
        limit: Int,
        outcome: HistoryLoad,
        pending: PendingChanges,
    ): HistoryLoad {
        val page = outcome as? HistoryLoad.Loaded
        val anchorIsStored = page != null || paged.findById(room, anchorId) != null
        val start = if (anchorIsStored) 0 else pending.messages.indexOfFirst { it.id == anchorId } + 1
        val noMoreStored = page != null || outcome == HistoryLoad.Empty
        val olderReadsFailed = anchorIsStored && !noMoreStored
        if (olderReadsFailed || (!anchorIsStored && start == 0)) return outcome
        val roomForPending = limit - (page?.messages?.size ?: 0)
        val pendingNew = pending.messages.asSequence().drop(start)
            .filter { it.id !in pending.deletedIds && paged.findById(room, it.id) == null }
            .take(roomForPending + 1)
            .toList()
        if (pendingNew.isEmpty()) return outcome
        val appended = pendingNew.take(roomForPending).map { applyPendingRead(it, pending) }
        return (page ?: HistoryLoad.Loaded(emptyList(), migrationPending = true, totalCount = pending.messages.size)).copy(
            messages = page?.messages.orEmpty() + appended,
            hasNewer = pendingNew.size > roomForPending,
        )
    }

    private fun applyPendingToOlderPage(
        paged: PagedMessageStore,
        room: String,
        outcome: HistoryLoad.Loaded,
        pending: PendingChanges,
    ): HistoryLoad.Loaded {
        val pendingById = pending.messages
            .filterNot { it.id in pending.deletedIds }
            .associateBy { it.id }
        val merged = outcome.messages.mapNotNull { base ->
            if (base.id in pending.deletedIds) return@mapNotNull null
            val adjustedBase = if (pending.markAllRead) markRead(base) else base
            val overlay = pendingById[base.id]
            if (overlay == null) {
                adjustedBase
            } else {
                mergeOverBase(adjustedBase, applyPendingRead(overlay, pending))
            }
        }
        val loaded = outcome.messages
        val loadedIds = loaded.mapTo(HashSet()) { it.id }
        val extraIds = (pending.messages.map { it.id } + pending.deletedIds)
            .filterNot { it in loadedIds }
            .toSet()
        val extraBases = extraIds.associateWith { id -> paged.findById(room, id) }
        fun isStored(id: String): Boolean = id in loadedIds || extraBases[id] != null
        val pendingNewCount = pending.messages.count {
            it.id !in pending.deletedIds && !isStored(it.id)
        }
        val deletedStoredCount = pending.deletedIds.count { isStored(it) }
        val totalCount = maxOf(outcome.totalCount - deletedStoredCount, 0) + pendingNewCount
        return outcome.copy(messages = merged, totalCount = totalCount)
    }

    /** Немедленно сбросить историю на диск, не дожидаясь debounce. */
    @Suppress("ReturnCount")
    fun requestFlush() {
        val messageStore = store ?: return
        val room = roomId ?: return
        val snapshot = messages.value
        if (snapshot.isEmpty()) return
        val generation = generation
        val paged = messageStore.pagedStoreOrNull
        if (loadFailed) {
            // Every mutation of a paged room is already durable in its delta overlay;
            // writing the visible window snapshot into pending.messages would corrupt it.
            if (paged != null) return
            scope.launch(storageDispatcher) {
                withContext(NonCancellable) {
                    bestEffort {
                        mutex.withLock {
                            if (generation != this@HistoryPersistence.generation || roomId != room || !isPendingMode()) {
                                return@withLock
                            }
                            if (snapshot == messages.value) {
                                persistPendingLocked(messageStore, room, generation, snapshot)
                            }
                        }
                    }
                }
            }
            return
        }
        if (!hasActiveHistory()) return
        if (paged != null && !migrationPending && !pendingActive) return
        scope.launch(storageDispatcher) {
            withContext(NonCancellable) {
                // Сначала дожидаемся удаления файла: запись не должна
                // проиграть гонку очистке, поставленной раньше.
                storeClearJob?.join()
                if (paged != null) {
                    bestEffort {
                        withContext(Dispatchers.Main.immediate) {
                            val expectedRevision = host.withStateLock {
                                capturePagedFlushRevision(generation, room, snapshot)
                            }
                            if (expectedRevision != null) {
                                settlePagedPending(paged, messageStore, room, generation, expectedRevision)
                            }
                        }
                    }
                } else {
                    bestEffort {
                        mutex.withLock {
                            if (generation != this@HistoryPersistence.generation) return@withLock
                            if (roomId != room || !mayPersistHistory()) return@withLock
                            if (snapshot != messages.value) return@withLock
                            persistSnapshot(messageStore, room, snapshot)
                        }
                    }
                }
            }
        }
    }

    /**
     * Дождаться финальной записи. Не дублирует [requestFlush]: тот лишь
     * планирует запись без блокировки, а этот нужен тестам debounce и явным
     * сценариям выхода, где важно дождаться результата на диске.
     */
    suspend fun flushNow() {
        val messageStore = store ?: return
        val room = roomId ?: return
        if (messages.value.isEmpty() && _issue.value != HistoryIssue.Save) return
        if (!hasActiveHistory()) return
        val paged = messageStore.pagedStoreOrNull
        if (paged != null && !migrationPending && !pendingActive) return
        withContext(NonCancellable) {
            // Очистка диска, запущенная раньше, должна завершиться до новой
            // записи: иначе она сотрёт только что сохранённые сообщения.
            // join — внутри NonCancellable: отмена вызывающего не должна
            // оставить «полузаписанное» состояние.
            storeClearJob?.join()
            // Явный flush ждёт публикацию активации: иначе snapshot-запись
            // молча пропускается под suppressPersist и сообщение не попадает на диск.
            loadJob?.join()
            // Поколение и снапшот читаем после join: clear() между ними
            // иначе пропустил бы снапшот «до очистки» на диск.
            val generation = generation
            val snapshot = messages.value
            if (snapshot.isEmpty() && _issue.value != HistoryIssue.Save) return@withContext
            if (paged != null) {
                if (!migrationPending && !pendingActive) return@withContext
                withContext(Dispatchers.Main.immediate) {
                    val expectedRevision = host.withStateLock {
                        capturePagedFlushRevision(generation, room, snapshot)
                    }
                    if (expectedRevision != null) {
                        settlePagedPending(paged, messageStore, room, generation, expectedRevision)
                    }
                }
            } else {
                withContext(storageDispatcher) {
                    mutex.withLock {
                        if (generation != this@HistoryPersistence.generation) return@withLock
                        if (roomId != room || !mayPersistHistory()) return@withLock
                        if (snapshot != messages.value) return@withLock
                        persistSnapshot(messageStore, room, snapshot)
                    }
                }
            }
        }
    }

    /**
     * Snapshot/generation check performed under the state lock immediately before
     * paged settle. Returns the revision observed under the state lock, or null when
     * settle must be skipped. A newer message that arrived while waiting for the lock
     * must not be overwritten by the old snapshot; its own commit will flush it later.
     */
    private fun capturePagedFlushRevision(
        generation: Int,
        room: String,
        snapshot: List<ChatMessage>,
    ): Long? {
        if (generation != this.generation || roomId != room || !mayPersistHistory()) return null
        if (snapshot != messages.value || (!migrationPending && !pendingActive)) return null
        return host.currentHistoryRevision()
    }

    /**
     * Post-publication/background pending maintenance for a paged room.
     * Storage I/O runs under the history mutex outside the state lock; publication
     * takes the state lock briefly and re-checks generation, room and revision so a
     * commit in the gap cannot be overwritten by a stale settled page.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun settlePagedPending(
        paged: PagedMessageStore,
        messageStore: MessageStore,
        room: String,
        generation: Int,
        expectedRevision: Long,
    ) {
        if (generation != this.generation || roomId != room || !mayPersistHistory()) return
        var publication: PagedPublication? = null
        var flushed = false
        withContext(storageDispatcher) {
            mutex.withLock {
                if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) return@withLock
                val freshPending = loadPendingSafe(messageStore, room)
                if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) return@withLock
                if (migrationPending) {
                    if (freshPending == null) {
                        pendingActive = true
                        _issue.value = HistoryIssue.Save
                        return@withLock
                    }
                    val migrated = migratePagedLocked(paged, room, generation)
                    if (migrated == null) {
                        // A failed retry must not drop the pending flag while the
                        // overlay still contains accepted mutations.
                        pendingActive = pendingActive || pendingHasChanges(freshPending)
                        _issue.value = HistoryIssue.Save
                        return@withLock
                    }
                    if (generation != this@HistoryPersistence.generation || roomId != room) return@withLock
                    val loaded = migrated.messages
                    val extraBases = lookupPendingBases(paged, room, loaded, freshPending)
                    val settled = buildPagedPublication(
                        paged,
                        room,
                        migrated,
                        loaded,
                        freshPending,
                        extraBases,
                    )
                    migrationPending = false
                    roomLoaded = true
                    loadFailed = false
                    // A successful migration makes the overlay applicable to the
                    // new store: flush it instead of leaving it for an unknown later retry.
                    flushed = flushPagedPendingLocked(paged, messageStore, room, generation, freshPending)
                    publication = settled
                } else {
                    when {
                        freshPending == null -> {
                            pendingActive = true
                            _issue.value = HistoryIssue.Save
                        }
                        pendingHasChanges(freshPending) -> {
                            flushed = flushPagedPendingLocked(paged, messageStore, room, generation, freshPending)
                        }
                        else -> pendingActive = false
                    }
                }
            }
        }
        withContext(Dispatchers.Main.immediate) {
            host.withStateLock {
                if (generation == this@HistoryPersistence.generation && roomId == room) {
                    val settledPublication = publication
                    if (settledPublication != null && host.currentHistoryRevision() == expectedRevision) {
                        host.onPagedHistoryLoaded(
                            loaded = settledPublication.messages,
                            oldestCursor = settledPublication.oldestCursor,
                            hasOlder = settledPublication.hasOlder,
                            totalCount = settledPublication.totalCount,
                            unreadCount = settledPublication.unreadCount,
                        )
                    }
                    if (flushed || settledPublication != null) host.onHistoryRevisionChanged()
                }
            }
        }
    }

    /** Commits the pending overlay into the bounded store without replacing the whole room. */
    private fun flushPagedPendingLocked(
        paged: PagedMessageStore,
        messageStore: MessageStore,
        room: String,
        generation: Int,
        pendingOverride: PendingChanges? = null,
    ): Boolean {
        if (generation != this.generation || roomId != room || !mayPersistHistory()) return false
        val pending = pendingOverride ?: loadPendingSafe(messageStore, room)
        if (pending == null) {
            pendingActive = true
            _issue.value = HistoryIssue.Save
            return false
        }
        // A room-wide read applies to rows already stored in the room, before the pending
        // overlay is written: records accepted after the read action must remain unread.
        var saved = !pending.markAllRead || markAllReadRecords(paged, room)
        if (saved && pending.markAllRead) {
            // Retire the room-wide operation before inserting later unread rows.
            // A crash or failed cleanup can then replay only the original read set.
            val checkpoint = pending.copy(markAllRead = false, messages = effectivePendingMessages(pending))
            saved = savePendingSafe(messageStore, room, checkpoint)
        }
        // Deferred merge: a duplicate created while the base record was not
        // reachable must not overwrite its completed photo or Read status, while
        // explicit upsert reactions remain authoritative (rolled-back keys disappear).
        val records = effectivePendingMessages(pending).map { record ->
            mergeAuthoritativeOverStored(paged.findById(room, record.id), record)
        }
        if (saved && records.isNotEmpty()) saved = saveRecords(paged, room, records)
        if (saved && pending.deletedIds.isNotEmpty()) saved = deleteRecords(paged, room, pending.deletedIds)
        if (saved) {
            if (clearPendingSafe(messageStore, room)) {
                pendingActive = false
                _issue.compareAndSet(HistoryIssue.Save, null)
                return true
            }
            pendingActive = true
            _issue.value = HistoryIssue.Save
        } else {
            pendingActive = true
            _issue.value = HistoryIssue.Save
        }
        return false
    }

    /** Retry a failed legacy import from its authenticated source without writing a partial page over it. */
    private fun migratePagedLocked(
        paged: PagedMessageStore,
        room: String,
        generation: Int,
    ): HistoryLoad.Loaded? {
        if (generation != this.generation || roomId != room || !mayPersistHistory()) return null
        val outcome = try {
            paged.openRoom(room, HISTORY_PAGE_SIZE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            HistoryLoad.Error
        }
        val loaded = outcome as? HistoryLoad.Loaded
        if (loaded == null || loaded.migrationPending) {
            _issue.value = HistoryIssue.Save
            return null
        }
        return loaded
    }

    /** Полная очистка истории (файл на диске тоже), упорядоченная со сменой комнаты. */
    suspend fun clear() {
        switchMutex.withLock {
            host.withStateLock {
                // Устаревшая загрузка, начатая до очистки, не должна вернуть историю.
                generation += 1
                loadJob?.cancel()
                loadJob = null
                suppressPersist = false
                loadFailed = false
                pendingActive = false
                migrationPending = false
                roomLoaded = false
                // Файл удалён, но комната остаётся активной: иначе после «Очистить
                // историю» при живом соединении новые сообщения жили бы только
                // в памяти (повторного Connected не будет, activateRoom не позовут).
                roomActive = isConnected()
                val generation = generation
                host.onHistoryCleared()
                scheduleClear(generation)
            }
        }
    }

    suspend fun retryClear() {
        if (_issue.value != HistoryIssue.Clear) return
        scheduleClear(generation)
        storeClearJob?.join()
        requestFlush()
    }

    private fun scheduleClear(generation: Int) {
        storeClearJob = store?.let { messageStore ->
            scope.launch(storageDispatcher) {
                bestEffort {
                    mutex.withLock {
                        // Запись, поставленная в очередь до очистки, не должна
                        // воскресить историю после удаления файла.
                        if (generation != this@HistoryPersistence.generation) return@withLock
                        val cleared = clearStore(messageStore)
                        if (generation == this@HistoryPersistence.generation) {
                            _issue.value = if (cleared) null else HistoryIssue.Clear
                        }
                    }
                }
            }
        }
    }

    /** Остановить фоновые задачи; последние сообщения при этом фиксируются. */
    fun close() {
        // B: сначала фиксируем последние сообщения, потом отменяем задачи.
        requestFlush()
        persistJob?.cancel()
        loadJob?.cancel()
        persistJob = null
        loadJob = null
        // Отменённая загрузка не успеет снять флаги; без сброса повторный
        // start() навсегда перестал бы сохранять историю.
        suppressPersist = false
        loadFailed = false
        roomActive = false
    }

    private fun readPage(store: PagedMessageStore, room: String, limit: Int): HistoryLoad = try {
        store.openRoom(room, limit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HistoryLoad.Error
    }

    private fun readOlder(store: PagedMessageStore, room: String, cursor: Long, limit: Int): HistoryLoad = try {
        store.loadOlder(room, cursor, limit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HistoryLoad.Error
    }

    private fun saveRecords(store: PagedMessageStore, room: String, records: List<ChatMessage>): Boolean = try {
        store.upsertMessages(room, records)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun deleteRecords(store: PagedMessageStore, room: String, ids: Set<String>): Boolean = try {
        store.deleteMessages(room, ids)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /** Waits until the activation load of this exact room/generation settles. */
    suspend fun awaitRoomLoad(room: String, generationAtRequest: Int) {
        // A second activateRoom for the same room/generation cancels and replaces
        // loadJob. Wait for the replacement activation too instead of returning
        // before any page has been published.
        while (generationAtRequest == generation && roomId == room) {
            val currentJob = loadJob ?: return
            currentJob.join()
            if (generationAtRequest != generation || roomId != room) return
            if (loadJob == null || loadJob === currentJob) return
        }
    }

    /**
     * Unread count of the model "stored room + pending overlay" without publishing
     * or flushing anything. Used by markRead in pending mode so stored unread rows
     * outside the loaded window (and incomplete photos) are not lost from the badge.
     */
    suspend fun pendingUnreadCount(room: String, generationAtRequest: Int): Int? {
        val messageStore = store ?: return null
        val paged = messageStore.pagedStoreOrNull ?: return null
        if (generationAtRequest != generation || roomId != room) return null
        return withContext(storageDispatcher) {
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock null
                if (migrationPending) return@withLock null
                val pending = loadPendingSafe(messageStore, room) ?: return@withLock null
                val pageOutcome = readPage(paged, room, HISTORY_PAGE_SIZE)
                val loaded = (pageOutcome as? HistoryLoad.Loaded)?.messages.orEmpty()
                val storedUnread = when (pageOutcome) {
                    is HistoryLoad.Loaded -> pageOutcome.unreadCount
                    HistoryLoad.Empty -> 0
                    else -> return@withLock null
                }
                val loadedById = loaded.associateBy { it.id }
                val extraIds = (pending.messages.map { it.id } + pending.deletedIds)
                    .filterNot { it in loadedById }
                    .toSet()
                val extraBases = extraIds.associateWith { id -> paged.findById(room, id) }
                fun baseOf(id: String): ChatMessage? = loadedById[id] ?: extraBases[id]
                val storedIncomplete = if (pending.markAllRead) {
                    val loadedOutcome = pageOutcome as? HistoryLoad.Loaded
                    storedIncompleteUnreadCount(
                        paged = paged,
                        room = room,
                        loaded = loaded,
                        oldestCursor = loadedOutcome?.oldestCursor,
                        hasOlder = loadedOutcome?.hasOlder == true,
                    )
                } else {
                    null
                }
                mergedUnreadCount(
                    storedUnread = storedUnread,
                    loaded = loaded,
                    pending = pending,
                    baseLookup = { id -> baseOf(id) },
                    storedIncompleteUnread = storedIncomplete,
                )
            }
        }
    }

    /** Stored unread count after a read commit, including incomplete photos left unread. */
    suspend fun unreadCountPaged(room: String, generationAtRequest: Int): Int? {
        val paged = store?.pagedStoreOrNull ?: return null
        if (generationAtRequest != generation || roomId != room) return null
        return withContext(storageDispatcher) {
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock null
                paged.unreadCount(room)
            }
        }
    }

    private fun markAllReadRecords(store: PagedMessageStore, room: String): Boolean = try {
        store.markAllRead(room)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    private fun markReadRecords(store: PagedMessageStore, room: String, ids: Set<String>): Boolean = try {
        store.markRead(room, ids)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    /**
     * Stored incomplete photo headers that remain unread. The bounded production store
     * answers from the manifest index; wrapped/custom stores fall back to paging.
     */
    @Suppress("TooGenericExceptionCaught", "LoopWithTooManyJumpStatements")
    private fun storedIncompleteUnreadCount(
        paged: PagedMessageStore,
        room: String,
        loaded: List<ChatMessage>,
        oldestCursor: Long?,
        hasOlder: Boolean,
    ): Int {
        val exact = (paged as? StoredUnreadMetadata)?.unreadIncompleteCount(room)
        if (exact != null) return exact
        var count = loaded.count { isUnread(it) && it.hasIncompleteImage }
        val seen = loaded.mapTo(HashSet()) { it.id }
        var cursor = oldestCursor
        var olderAvailable = hasOlder
        while (olderAvailable && cursor != null) {
            val older = try {
                paged.loadOlder(room, cursor, HISTORY_PAGE_SIZE)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                break
            } as? HistoryLoad.Loaded ?: break
            older.messages.forEach { message ->
                if (isUnread(message) && message.hasIncompleteImage && seen.add(message.id)) count += 1
            }
            val nextCursor = older.oldestCursor
            if (nextCursor == cursor) break
            cursor = nextCursor
            olderAvailable = older.hasOlder
        }
        return count
    }

    private fun mergedUnreadCount(
        storedUnread: Int,
        loaded: List<ChatMessage>,
        pending: PendingChanges,
        baseLookup: (String) -> ChatMessage?,
        storedIncompleteUnread: Int?,
    ): Int {
        val deletedBases = pending.deletedIds.mapNotNull(baseLookup)
        val deletedUnread = deletedBases.count(::isUnread)
        val deletedIncompleteUnread = deletedBases.count { isUnread(it) && it.hasIncompleteImage }
        var count = if (pending.markAllRead) {
            // A room-wide read still leaves stored incomplete photo headers unread.
            val storedIncomplete = storedIncompleteUnread
                ?: loaded.count { isUnread(it) && it.hasIncompleteImage }
            storedIncomplete - deletedIncompleteUnread
        } else {
            storedUnread - deletedUnread
        }
        val loadedById = loaded.associateBy { it.id }
        pending.messages.forEach { record ->
            if (record.id in pending.deletedIds) return@forEach
            val base = loadedById[record.id] ?: baseLookup(record.id)
            if (base != null) {
                val baseAfterGlobal = if (pending.markAllRead) markRead(base) else base
                val effective = preserveBaseRead(baseAfterGlobal, applyPendingRead(record, pending))
                count += (if (isUnread(effective)) 1 else 0) - (if (isUnread(baseAfterGlobal)) 1 else 0)
            } else if (isUnread(applyPendingRead(record, pending))) {
                count += 1
            }
        }
        return maxOf(count, 0)
    }

    private fun loadedCountUnread(messages: List<ChatMessage>): Int = messages.count { isUnread(it) }

    private fun isUnread(m: ChatMessage): Boolean = m.isUnreadIncoming

    fun read(store: MessageStore, room: String): HistoryLoad = try {
        store.loadOutcome(room)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        HistoryLoad.Error
    }

    fun save(store: MessageStore, room: String, snapshot: List<ChatMessage>): Boolean = try {
        store.save(room, snapshot)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun clearStore(store: MessageStore): Boolean = try {
        store.clear()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}
