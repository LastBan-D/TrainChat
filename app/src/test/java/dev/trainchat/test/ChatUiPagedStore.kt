package dev.trainchat.test

import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.PagedMessageStore
import dev.trainchat.chat.PendingDeleteIntent
import dev.trainchat.chat.PendingDeleteStore

internal class ChatUiPagedStore :
    PagedMessageStore,
    PendingDeleteStore {
    val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
    val pendingDeletes = mutableListOf<PendingDeleteIntent>()
    var openOutcome: HistoryLoad? = null
    var loadOlderOutcome: HistoryLoad? = null
    var failWrites = false

    override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

    override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
        if (failWrites) return false
        rooms[roomId] = messages.toMutableList()
        return true
    }

    override fun clear(): Boolean {
        rooms.clear()
        return true
    }

    override fun rememberPendingDelete(intent: PendingDeleteIntent): Boolean {
        if (intent !in pendingDeletes) pendingDeletes += intent
        return true
    }

    override fun pendingDeleteIntents(): List<PendingDeleteIntent> = pendingDeletes.toList()

    override fun completePendingDelete(intent: PendingDeleteIntent): Boolean = pendingDeletes.remove(intent)

    override fun openRoom(roomId: String, limit: Int): HistoryLoad {
        openOutcome?.let { return it }
        val all = rooms[roomId].orEmpty()
        if (all.isEmpty()) return HistoryLoad.Empty
        val page = all.takeLast(limit)
        return HistoryLoad.Loaded(
            messages = page,
            oldestCursor = page.firstOrNull()?.sentAtMillis,
            hasOlder = all.size > page.size,
            totalCount = all.size,
        )
    }

    override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
        loadOlderOutcome?.let { return it }
        val all = rooms[roomId].orEmpty()
        val older = all.filter { it.sentAtMillis < beforeCursor }
        if (older.isEmpty()) return HistoryLoad.Empty
        val page = older.takeLast(limit)
        return HistoryLoad.Loaded(
            messages = page,
            oldestCursor = page.firstOrNull()?.sentAtMillis,
            hasOlder = older.size > page.size,
            totalCount = all.size,
        )
    }

    override fun findById(roomId: String, id: String): ChatMessage? = rooms[roomId]?.firstOrNull { it.id == id }

    override fun loadRelative(roomId: String, anchorId: String, limit: Int, newer: Boolean): HistoryLoad {
        val all = rooms[roomId].orEmpty()
        val anchor = all.indexOfFirst { it.id == anchorId }
        if (anchor < 0) return HistoryLoad.Empty
        val start = if (newer) anchor + 1 else (anchor - limit).coerceAtLeast(0)
        val end = if (newer) (start + limit).coerceAtMost(all.size) else anchor
        if (start == end) return HistoryLoad.Empty
        val page = all.subList(start, end)
        return HistoryLoad.Loaded(
            messages = page.toList(),
            oldestCursor = page.first().sentAtMillis,
            hasOlder = start > 0,
            hasNewer = end < all.size,
            totalCount = all.size,
        )
    }

    override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
        if (failWrites) return false
        val list = rooms.getOrPut(roomId) { mutableListOf() }
        messages.forEach { message ->
            val index = list.indexOfFirst { it.id == message.id }
            if (index >= 0) list[index] = message else list.add(message)
        }
        return true
    }

    override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
        if (failWrites) return false
        rooms[roomId]?.removeAll { it.id in ids }
        return true
    }

    override fun markAllRead(roomId: String): Boolean {
        if (failWrites) return false
        rooms[roomId]?.replaceAll {
            if (!it.isMine && !it.isSystem) it.copy(status = MessageStatus.Read) else it
        }
        return true
    }

    override fun findRetryableMine(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
    ): List<ChatMessage> = rooms[roomId].orEmpty().filter {
        it.isMine &&
            it.status in setOf(
                MessageStatus.Failed,
                MessageStatus.Sending,
                MessageStatus.Sent,
                MessageStatus.Delivered,
            )
    }
}
