package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.model.isUnreadIncoming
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
        val unreadCount: Int = messages.count { it.isUnreadIncoming },
        val hasNewer: Boolean = false,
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

    /** True after explicit deletion or history clear, null if deletion metadata is unavailable. */
    fun wasDiscarded(roomId: String, id: String): Boolean? = false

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

/** Durable retry information for a locally committed delete sent to one original peer. */
data class PendingDeleteIntent(
    val roomId: String,
    val messageId: String,
    val recipientKey: String,
    val signingRoomId: String,
)

/** Storage capability required before sending a delete that may need recovery after process death. */
interface PendingDeleteStore {
    fun rememberPendingDelete(intent: PendingDeleteIntent): Boolean

    /** null means the intent directory could not be read. */
    fun pendingDeleteIntents(): List<PendingDeleteIntent>?

    fun hasPendingDelete(
        roomId: String,
        messageId: String,
    ): Boolean? = pendingDeleteIntents()?.any { it.roomId == roomId && it.messageId == messageId }

    fun completePendingDelete(intent: PendingDeleteIntent): Boolean
}

/** Extra unread metadata exposed by the bounded paged store without loading pages. */
internal interface StoredUnreadMetadata {
    /** Number of unread incoming records whose photo header is still incomplete; null if unavailable. */
    fun unreadIncompleteCount(roomId: String): Int?

    fun unreadIncompleteIds(roomId: String): List<String> = emptyList()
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

interface MessageLookup {
    fun findById(roomId: String, id: String): ChatMessage?

    fun lookup(roomId: String, id: String): Result<ChatMessage?> = Result.success(findById(roomId, id))
}

/** Opaque in-process boundary for a bounded scan of stored messages. */
data class MessageScanCursor(val sentAtMillis: Long, val id: String)

/** One bounded page; null [nextCursor] means the scan reached the end. */
data class MessageScanPage<T>(val items: List<T>, val nextCursor: MessageScanCursor?)

/**
 * Recovery scan operations are separate from regular page mutations so the repository can depend
 * on a narrow port for resumable reconnect walks.
 */
interface PagedMessageScanStore :
    MessageStore,
    MessageLookup {
    fun findRetryableIds(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
    ): List<String>? = findRetryableMine(roomId, sinceMillis, recipientKey).map { it.id }

    fun findRetryableMine(roomId: String, sinceMillis: Long, recipientKey: String? = null): List<ChatMessage>

    fun findReadReceiptTargets(roomId: String): List<Pair<String, String>> {
        val loaded = (openRoom(roomId, READ_RECEIPT_SCAN_PAGE) as? HistoryLoad.Loaded)?.messages.orEmpty()
        return loaded.filter {
            !it.isMine && !it.isSystem && it.status == MessageStatus.Read && !it.hasIncompleteImage
        }.mapNotNull { message ->
            message.senderId?.takeIf { it.isNotBlank() }?.let { message.id to it }
        }
    }

    fun openRoom(roomId: String, limit: Int): HistoryLoad

    fun findRetryableIdsPage(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
        after: MessageScanCursor?,
        limit: Int,
    ): MessageScanPage<String>? = try {
        val ordered = findRetryableIds(roomId, sinceMillis, recipientKey)?.mapNotNull { id ->
            val lookup = lookup(roomId, id)
            if (lookup.isFailure) return null
            lookup.getOrNull()?.let { it.id to it.sentAtMillis }
        }?.sortedWith(compareBy<Pair<String, Long>> { it.second }.thenBy { it.first }) ?: return null
        val afterCursor = ordered.filter { (id, sentAt) ->
            after == null || sentAt > after.sentAtMillis || sentAt == after.sentAtMillis && id > after.id
        }
        val pageSize = limit.coerceAtLeast(1)
        val page = afterCursor.take(pageSize + 1)
        val hasMore = page.size > pageSize
        val visible = page.take(pageSize)
        MessageScanPage(
            items = visible.map { it.first },
            nextCursor = visible.lastOrNull()?.takeIf { hasMore }?.let { MessageScanCursor(it.second, it.first) },
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    fun findReadReceiptTargetsPage(
        roomId: String,
        after: MessageScanCursor?,
        limit: Int,
    ): MessageScanPage<Pair<String, String>>? = try {
        val ordered = findReadReceiptTargets(roomId).mapNotNull { (id, sender) ->
            val lookup = lookup(roomId, id)
            if (lookup.isFailure) return null
            lookup.getOrNull()?.let { Triple(it.sentAtMillis, id, sender) }
        }.sortedWith(compareBy<Triple<Long, String, String>> { it.first }.thenBy { it.second })
        val afterCursor = ordered.filter { candidate ->
            after == null ||
                candidate.first > after.sentAtMillis ||
                candidate.first == after.sentAtMillis &&
                candidate.second > after.id
        }
        val pageSize = limit.coerceAtLeast(1)
        val page = afterCursor.take(pageSize + 1)
        val hasMore = page.size > pageSize
        val visible = page.take(pageSize)
        MessageScanPage(
            items = visible.map { it.second to it.third },
            nextCursor = visible.lastOrNull()?.takeIf { hasMore }?.let { MessageScanCursor(it.first, it.second) },
        )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    companion object {
        const val READ_RECEIPT_SCAN_PAGE = 100_000
    }
}

/**
 * Bounded store operations used by the production repository. Older snapshot stores keep the
 * [MessageStore] adapter above, while the encrypted per-room implementation overrides these with
 * paged reads and copy-on-write record commits.
 */
interface PagedMessageStore : PagedMessageScanStore {
    /** False for snapshot adapters that expose the interface only for test compatibility. */
    val supportsPaging: Boolean get() = true

    /** Loads messages older than [beforeCursor], keeping stable local order. */
    fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad

    /** Loads the nearest page on either side of a retained message. */
    fun loadRelative(roomId: String, anchorId: String, limit: Int, newer: Boolean): HistoryLoad = HistoryLoad.Error

    /** Inserts or updates bounded records atomically before returning true. */
    fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean

    fun deleteMessages(roomId: String, ids: Set<String>): Boolean

    /** Marks every complete incoming record of the room read and returns true only when committed. */
    fun markAllRead(roomId: String): Boolean

    /** Marks only the given complete records read; default adapts snapshot stores via find/upsert. */
    fun markRead(roomId: String, ids: Set<String>): Boolean {
        if (ids.isEmpty()) return true
        val updated = ids.mapNotNull { id ->
            findById(roomId, id)?.takeIf {
                it.isUnreadIncoming && !it.hasIncompleteImage
            }?.copy(status = MessageStatus.Read)
        }
        return updated.isEmpty() || upsertMessages(roomId, updated)
    }

    /** Remaining unread count in the stored room after a partial/room-wide read. */
    fun unreadCount(roomId: String): Int? = null

    companion object {
        const val READ_RECEIPT_SCAN_PAGE = PagedMessageScanStore.READ_RECEIPT_SCAN_PAGE
    }
}

/** Production paged stores only; legacy snapshot stores keep the full-list persistence path. */
val MessageStore.pagedStoreOrNull: PagedMessageStore?
    get() = (this as? PagedMessageStore)?.takeIf { it.supportsPaging }
