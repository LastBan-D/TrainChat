package dev.trainchat.chat

import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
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
@Suppress("TooManyFunctions")
internal class HistoryPersistence(
    private val store: MessageStore?,
    private val scope: CoroutineScope,
    private val messages: StateFlow<List<ChatMessage>>,
    private val storageDispatcher: CoroutineDispatcher,
    private val isConnected: () -> Boolean,
    private val expectedRoom: (() -> String?)?,
    private val persistDebounceMs: Long,
    private val host: Host,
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

        /** Предыдущая страница вставлена перед текущим окном. */
        fun onOlderHistoryLoaded(
            older: List<ChatMessage>,
            oldestCursor: Long?,
            hasOlder: Boolean,
            totalCount: Int,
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
    }

    private val _issue = MutableStateFlow<HistoryIssue?>(null)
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
    ): Boolean {
        if (!isPendingMode()) return true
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
        val byId = LinkedHashMap<String, ChatMessage>()
        existing.messages.forEach { message -> byId[message.id] = message }
        snapshot.forEach { message ->
            // Concurrent/late snapshots must not downgrade a stored Read or erase
            // an already completed photo attachment of the same record.
            byId[message.id] = mergeOverBase(byId[message.id], message)
        }
        // Record mutation outside the loaded 50-message window: keep the updated
        // record in the overlay instead of silently dropping it when only the
        // visible window snapshot was persisted.
        upserts.forEach { message ->
            byId[message.id] = mergeOverBase(byId[message.id], message)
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

    private fun effectivePendingMessages(pending: PendingChanges): List<ChatMessage> = pending.messages
        .filterNot { it.id in pending.deletedIds }
        .map { record -> applyPendingRead(record, pending) }

    private fun mergePending(base: List<ChatMessage>, pending: PendingChanges): List<ChatMessage> {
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
            } else {
                positions[effective.id] = merged.size
                merged += effective
            }
        }
        return merged
    }

    /** Pending overlay record (not yet flushed) for a record outside the loaded window. */
    suspend fun findPendingRecord(room: String, generationAtRequest: Int, id: String): ChatMessage? {
        if (generationAtRequest != generation || roomId != room || !isPendingMode()) return null
        val messageStore = store ?: return null
        // Do not wait for the history mutex here: during activation it is held
        // across the storage read, and an inbound duplicate must still be acked.
        return withContext(storageDispatcher) {
            loadPendingSafe(messageStore, room)?.messages?.firstOrNull { it.id == id }
        }
    }

    /** Commits a bounded repository mutation under the history/clear lock. */
    suspend fun commitPaged(
        room: String,
        generationAtRequest: Int,
        upserts: List<ChatMessage>,
        deletes: Set<String>,
    ): Boolean {
        val paged = store?.pagedStoreOrNull ?: return true
        if (generationAtRequest != generation || roomId != room) return false
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock false
                if (!isReady(room) || !mayPersistHistory()) return@withLock false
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
     * Вызывается из AppGraph при `ConnectionStatus.Connected`.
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
            val pendingResult: PendingChanges? = mutex.withLock { loadPendingSafe(messageStore, room) }
            val pendingChanges = pendingResult ?: PendingChanges()
            // Tombstones may point at unread records outside the loaded page; the
            // stored unread count still includes them until the overlay is flushed.
            val deletedStoreUnread = if (paged != null && pendingChanges.deletedIds.isNotEmpty()) {
                mutex.withLock {
                    pendingChanges.deletedIds.count { id ->
                        paged.findById(room, id)?.let(::isUnread) == true
                    }
                }
            } else {
                0
            }

            var loaded: List<ChatMessage> = emptyList()
            // Publication is serialized with repository mutations (stateMutex):
            // a mutation that observed pending mode must finish its overlay write
            // before activation can publish and flip pendingActive back to false.
            val merged = withContext(Dispatchers.Main.immediate) {
                host.withStateLock {
                    if (generation != this@HistoryPersistence.generation || roomId != room) return@withStateLock null
                    if (outcome is HistoryLoad.Error || outcome is HistoryLoad.Unsupported || pendingResult == null) {
                        loadFailed = true
                        _issue.value = HistoryIssue.Read
                        roomActive = false
                        suppressPersist = false
                        pendingActive = true
                        val visible = host.onHistoryLoaded(pendingChanges.messages)
                        host.onLoadError(room)
                        return@withStateLock visible
                    }
                    val loadedOutcome = outcome as? HistoryLoad.Loaded
                    loaded = loadedOutcome?.messages.orEmpty()
                    val baseWithPending = mergePending(loaded, pendingChanges)
                    val all = if (paged != null) {
                        val pendingNew = pendingChanges.messages.filter { pending ->
                            pending.id !in pendingChanges.deletedIds && loaded.none { it.id == pending.id }
                        }
                        val unread = mergedUnreadCount(loadedOutcome, loaded, pendingChanges, deletedStoreUnread)
                        host.onPagedHistoryLoaded(
                            loaded = baseWithPending,
                            oldestCursor = loadedOutcome?.oldestCursor,
                            hasOlder = loadedOutcome?.hasOlder ?: false,
                            totalCount = maxOf(loadedOutcome?.totalCount ?: loaded.size, loaded.size + pendingNew.size),
                            unreadCount = unread,
                        )
                    } else {
                        host.onHistoryLoaded(baseWithPending)
                    }
                    roomLoaded = true
                    loadFailed = false
                    migrationPending = loadedOutcome?.migrationPending == true
                    // Не сбрасываем pendingActive по устаревшему снапшоту: записи,
                    // принятые после захвата pendingChanges, ещё предстоит сбросить
                    // в пост-публикационной сверке ниже. При migrationPending хранилище
                    // обязано отклонять записи до миграции — pending не включаем.
                    pendingActive = pendingHasChanges(pendingChanges) || (pendingActive && !migrationPending)
                    _issue.compareAndSet(HistoryIssue.Read, null)
                    if (migrationPending) {
                        _issue.compareAndSet(null, HistoryIssue.Save)
                    }
                    suppressPersist = false
                    all
                }
            }

            if (merged == null) return@launch
            if (paged != null) {
                storeClearJob?.join()
                bestEffort {
                    mutex.withLock {
                        if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) {
                            return@withLock
                        }
                        // Свежий перечит под тем же локом: pending-снапшот публикации
                        // мог устареть — записи окна активации не должны потеряться
                        // ни из flush-решения, ни из флага pendingActive.
                        val freshPending = loadPendingSafe(messageStore, room)
                        when {
                            freshPending == null -> {
                                pendingActive = true
                                _issue.value = HistoryIssue.Save
                            }
                            migrationPending -> {
                                val migrated = retryPagedMigrationLocked(paged, room, generation)
                                // Overlay, принятый в окне миграции, не сбрасываем флагом:
                                // после успешной миграции его дозагрузит ближайший flush.
                                if (migrated) pendingActive = pendingHasChanges(freshPending)
                            }
                            pendingHasChanges(freshPending) ->
                                flushPagedPendingLocked(paged, messageStore, room, generation)
                            else -> pendingActive = false
                        }
                    }
                }
                return@launch
            }
            storeClearJob?.join()
            bestEffort {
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

    suspend fun loadOlderPage(
        room: String,
        generationAtRequest: Int,
        beforeCursor: Long,
        limit: Int,
    ): HistoryLoad {
        val paged = store?.pagedStoreOrNull ?: return HistoryLoad.Empty
        if (generationAtRequest != generation || roomId != room) return HistoryLoad.Empty
        return withContext(storageDispatcher) {
            storeClearJob?.join()
            mutex.withLock {
                if (generationAtRequest != generation || roomId != room) return@withLock HistoryLoad.Empty
                readOlder(paged, room, beforeCursor, limit)
            }
        }
    }

    /** Немедленно сбросить историю на диск, не дожидаясь debounce. */
    fun requestFlush() {
        val messageStore = store ?: return
        val room = roomId ?: return
        val snapshot = messages.value
        if (snapshot.isEmpty()) return
        val generation = generation
        if (loadFailed) {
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
        val paged = messageStore.pagedStoreOrNull
        if (paged != null && !migrationPending && !pendingActive) return
        scope.launch(storageDispatcher) {
            withContext(NonCancellable) {
                // Сначала дожидаемся удаления файла: запись не должна
                // проиграть гонку очистке, поставленной раньше.
                storeClearJob?.join()
                bestEffort {
                    mutex.withLock {
                        if (generation != this@HistoryPersistence.generation) return@withLock
                        if (roomId != room || !mayPersistHistory()) return@withLock
                        // Пока ждали лок, могло прийти новое сообщение: старый
                        // снапшот не должен затереть более свежий (его запишет
                        // следующий debounce).
                        if (snapshot != messages.value) return@withLock
                        if (paged != null && migrationPending) {
                            retryPagedMigrationLocked(paged, room, generation)
                        } else if (paged != null) {
                            if (pendingActive) flushPagedPendingLocked(paged, messageStore, room, generation)
                        } else {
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
        withContext(storageDispatcher + NonCancellable) {
            // Очистка диска, запущенная раньше, должна завершиться до новой
            // записи: иначе она сотрёт только что сохранённые сообщения.
            // join — внутри NonCancellable: отмена вызывающего не должна
            // оставить «полузаписанное» состояние.
            storeClearJob?.join()
            // Поколение и снапшот читаем после join: clear() между ними
            // иначе пропустил бы снапшот «до очистки» на диск.
            val generation = generation
            val snapshot = messages.value
            if (snapshot.isEmpty() && _issue.value != HistoryIssue.Save) return@withContext
            mutex.withLock {
                if (generation != this@HistoryPersistence.generation) return@withLock
                if (roomId != room || !mayPersistHistory()) return@withLock
                // Пока ждали лок, могло прийти новое сообщение: старый
                // снапшот не должен затереть более свежий.
                if (snapshot != messages.value) return@withLock
                if (paged != null && migrationPending) {
                    retryPagedMigrationLocked(paged, room, generation)
                } else if (paged != null) {
                    if (pendingActive) flushPagedPendingLocked(paged, messageStore, room, generation)
                } else {
                    persistSnapshot(messageStore, room, snapshot)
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
    ) {
        if (generation != this.generation || roomId != room || !mayPersistHistory()) return
        val pending = loadPendingSafe(messageStore, room)
        if (pending == null) {
            pendingActive = true
            _issue.value = HistoryIssue.Save
            return
        }
        // A room-wide read applies to rows already stored in the room, before the pending
        // overlay is written: records accepted after the read action must remain unread.
        var saved = !pending.markAllRead || markAllReadRecords(paged, room)
        // Deferred merge: a duplicate created while the base record was not
        // reachable must not overwrite its completed photo or Read status.
        val records = effectivePendingMessages(pending).map { record ->
            mergeOverBase(paged.findById(room, record.id), record)
        }
        if (saved && records.isNotEmpty()) saved = saveRecords(paged, room, records)
        if (saved && pending.deletedIds.isNotEmpty()) saved = deleteRecords(paged, room, pending.deletedIds)
        if (saved) {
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
    }

    /** Retry a failed legacy import from its authenticated source without writing a partial page over it. */
    private suspend fun retryPagedMigrationLocked(
        paged: PagedMessageStore,
        room: String,
        generation: Int,
    ): Boolean {
        if (generation != this.generation || roomId != room || !mayPersistHistory()) return false
        val outcome = paged.openRoom(room, HISTORY_PAGE_SIZE)
        val loaded = outcome as? HistoryLoad.Loaded
        if (loaded == null || loaded.migrationPending) {
            _issue.value = HistoryIssue.Save
            return false
        }
        return withContext(Dispatchers.Main.immediate) {
            if (generation != this@HistoryPersistence.generation || roomId != room || !mayPersistHistory()) {
                return@withContext false
            }
            host.onPagedHistoryLoaded(
                loaded = loaded.messages,
                oldestCursor = loaded.oldestCursor,
                hasOlder = loaded.hasOlder,
                totalCount = loaded.totalCount,
                unreadCount = loaded.unreadCount,
            )
            roomLoaded = true
            loadFailed = false
            migrationPending = false
            _issue.value = null
            true
        }
    }

    /** Полная очистка истории (файл на диске тоже). */
    fun clear() {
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

    private fun mergedUnreadCount(
        loadedOutcome: HistoryLoad.Loaded?,
        loaded: List<ChatMessage>,
        pending: PendingChanges,
        deletedStoreUnread: Int = 0,
    ): Int {
        var count = if (pending.markAllRead) 0 else (loadedOutcome?.unreadCount ?: loadedCountUnread(loaded))
        if (!pendingHasChanges(pending)) return maxOf(count, 0)
        if (!pending.markAllRead) count -= deletedStoreUnread
        val baseById = loaded.associateBy { it.id }
        val deleted = pending.deletedIds
        pending.messages.forEach { record ->
            if (record.id in deleted) return@forEach
            val base = baseById[record.id]
            if (base != null && !pending.markAllRead && isUnread(base)) count -= 1
            val effective = preserveBaseRead(base, applyPendingRead(record, pending))
            if (isUnread(effective)) count += 1
        }
        return maxOf(count, 0)
    }

    private fun loadedCountUnread(messages: List<ChatMessage>): Int = messages.count { isUnread(it) }

    private fun isUnread(m: ChatMessage): Boolean = !m.isMine && !m.isSystem && m.status != MessageStatus.Read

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
