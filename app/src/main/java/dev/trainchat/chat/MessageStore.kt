package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import kotlinx.coroutines.CancellationException

/** Результат чтения истории с защитой от перезаписи при ошибке/новой схеме. */
sealed interface HistoryLoad {
    data class Loaded(
        val messages: List<ChatMessage>,
        val migrationPending: Boolean = false,
        /** Stable local sequence of the oldest message in this page, when the store pages history. */
        val oldestCursor: Long? = null,
        val hasOlder: Boolean = false,
        val totalCount: Int = messages.size,
        val unreadCount: Int = messages.count { !it.isMine && !it.isSystem && it.status != MessageStatus.Read },
    ) : HistoryLoad
    data object Empty : HistoryLoad
    data object Error : HistoryLoad
    data class Unsupported(val schemaVersion: Int) : HistoryLoad
}

/** Порт доменного слоя; файловая реализация находится в `data`. */
interface MessageStore {
    fun load(roomId: String): List<ChatMessage>

    fun loadOutcome(roomId: String): HistoryLoad = try {
        val messages = load(roomId)
        if (messages.isEmpty()) HistoryLoad.Empty else HistoryLoad.Loaded(messages)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        HistoryLoad.Error
    }

    fun save(roomId: String, messages: List<ChatMessage>): Boolean
    fun clear(): Boolean

    /**
     * Отдельные от снимка комнаты записи, принятые пока история не читается.
     * null — хранилище недоступно/повреждено; пустой список — записей нет.
     */
    fun loadPending(roomId: String): List<ChatMessage>? = emptyList()

    fun savePending(roomId: String, messages: List<ChatMessage>): Boolean = false

    fun loadPendingChanges(roomId: String): PendingChanges? = loadPending(roomId)?.let { PendingChanges(messages = it) }

    fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean = savePending(roomId, changes.messages)

    fun clearPending(roomId: String): Boolean = true
}

/**
 * Durable overlay accepted while the room snapshot was unreadable or its merge is pending.
 * [deletedIds] are tombstones that win over older base rows; [markAllRead] remembers a room-wide
 * read action that also covers older rows of the stored room.
 *
 * [readIds] is the time boundary of a precise pending read action: only the listed pending
 * message ids (those visible when the user acted) become read. `null` means a legacy boolean-only
 * mark-all-read overlay written before the boundary was recorded; it keeps the historical
 * room-wide behaviour for records already present in that overlay.
 */
data class PendingChanges(
    val messages: List<ChatMessage> = emptyList(),
    val deletedIds: Set<String> = emptySet(),
    val markAllRead: Boolean = false,
    val readIds: Set<String>? = null,
)

/**
 * Bounded store operations used by the production repository. Older snapshot stores keep the
 * [MessageStore] adapter above, while the encrypted per-room implementation overrides these with
 * paged reads and copy-on-write record commits.
 */
interface PagedMessageStore : MessageStore {
    /** False for snapshot adapters that expose the interface only for test compatibility. */
    val supportsPaging: Boolean get() = true

    /** Opens the newest page. [HistoryLoad.Loaded.oldestCursor] can be passed to [loadOlder]. */
    fun openRoom(roomId: String, limit: Int): HistoryLoad

    /** Loads messages older than [beforeCursor], keeping stable local order. */
    fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad

    fun findById(roomId: String, id: String): ChatMessage?

    /** Inserts or updates bounded records atomically before returning true. */
    fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean

    fun deleteMessages(roomId: String, ids: Set<String>): Boolean

    /** Marks every incoming record of the room read and returns true only when committed. */
    fun markAllRead(roomId: String): Boolean

    /** Returns failed or interrupted outgoing records, including paged-out rows. */
    fun findRetryableMine(roomId: String, sinceMillis: Long): List<ChatMessage>
}

/** Production paged stores only; legacy snapshot stores keep the full-list persistence path. */
val MessageStore.pagedStoreOrNull: PagedMessageStore?
    get() = (this as? PagedMessageStore)?.takeIf { it.supportsPaging }
