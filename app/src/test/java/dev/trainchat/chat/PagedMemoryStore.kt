package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage

internal class PagedMemoryStore :
    PagedMessageStore,
    PendingDeleteStore {
    val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
    private val pendingDeleteQueue = mutableListOf<PendingDeleteIntent>()
    var openOutcome: HistoryLoad? = null
    var openHasOlder: Boolean? = null
    var olderOutcome: HistoryLoad? = null
    var failWrites = false
    var failMarkAllRead = false
    var failMarkRead = false
    var failClear = false
    var failPending = false
    var failClearPending = false
    var failRememberPendingDelete = false
    var storedReadTargets: List<Pair<String, String>> = emptyList()
    var unreadCountResult: Int? = null
    var pending: PendingChanges? = null
    var clearCalls = 0
    var onSavePending: ((String, PendingChanges) -> Boolean?)? = null
    var onMarkAllRead: (() -> Unit)? = null

    private fun records(roomId: String): MutableList<ChatMessage> = rooms.getOrPut(roomId) { mutableListOf() }

    override fun load(roomId: String): List<ChatMessage> = records(roomId).toList()

    override fun loadOutcome(roomId: String): HistoryLoad = openOutcome ?: super.loadOutcome(roomId)

    override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
        if (failWrites) return false
        records(roomId).apply {
            clear()
            addAll(messages)
        }
        return true
    }

    override fun clear(): Boolean {
        clearCalls += 1
        if (failClear) throw IllegalStateException("clear failed")
        rooms.clear()
        pending = null
        return true
    }

    var openCalls = 0

    override fun openRoom(roomId: String, limit: Int): HistoryLoad {
        openCalls += 1
        openOutcome?.let { return it }
        val all = records(roomId)
        val page = all.takeLast(limit)
        return HistoryLoad.Loaded(
            messages = page,
            oldestCursor = page.firstOrNull()?.sentAtMillis,
            hasOlder = openHasOlder ?: (all.size > page.size),
            totalCount = all.size,
            unreadCount = page.count {
                !it.isMine && !it.isSystem && it.status != MessageStatus.Read
            },
        )
    }

    override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
        olderOutcome?.let { return it }
        val older = records(roomId).filter { it.sentAtMillis < beforeCursor }
        val page = older.takeLast(limit)
        return HistoryLoad.Loaded(
            messages = page,
            oldestCursor = page.firstOrNull()?.sentAtMillis,
            hasOlder = older.size > page.size,
            totalCount = records(roomId).size,
        )
    }

    override fun findById(roomId: String, id: String): ChatMessage? = rooms[roomId]?.firstOrNull { it.id == id }

    override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
        if (failWrites) return false
        val list = records(roomId)
        messages.forEach { message ->
            val index = list.indexOfFirst { it.id == message.id }
            if (index >= 0) list[index] = message else list.add(message)
        }
        return true
    }

    override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
        if (failWrites) return false
        records(roomId).removeAll { it.id in ids }
        return true
    }

    override fun rememberPendingDelete(intent: PendingDeleteIntent): Boolean {
        if (failRememberPendingDelete) return false
        val existing = pendingDeleteQueue.firstOrNull { it.roomId == intent.roomId && it.messageId == intent.messageId }
        if (existing != null) return existing == intent
        pendingDeleteQueue += intent
        return true
    }

    override fun pendingDeleteIntents(): List<PendingDeleteIntent> = pendingDeleteQueue.toList()

    override fun completePendingDelete(intent: PendingDeleteIntent): Boolean = pendingDeleteQueue.removeAll { it == intent }

    override fun markAllRead(roomId: String): Boolean {
        onMarkAllRead?.invoke()
        if (failMarkAllRead) return false
        records(roomId).replaceAll { message ->
            val readable = !message.isMine &&
                !message.isSystem &&
                message.status != MessageStatus.Read
            if (readable && !message.hasIncompleteImage) {
                message.copy(status = MessageStatus.Read)
            } else {
                message
            }
        }
        return true
    }

    override fun markRead(roomId: String, ids: Set<String>): Boolean {
        if (failMarkRead) return false
        return super.markRead(roomId, ids)
    }

    override fun findRetryableMine(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
    ): List<ChatMessage> = records(roomId).filter {
        it.isMine &&
            it.status != MessageStatus.Read &&
            (it.sentAtMillis >= sinceMillis || (recipientKey != null && it.recipientKey == recipientKey))
    }

    override fun findReadReceiptTargets(roomId: String): List<Pair<String, String>> = storedReadTargets

    override fun unreadCount(roomId: String): Int? = unreadCountResult

    override fun loadPendingChanges(roomId: String): PendingChanges = pending ?: PendingChanges()

    override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
        onSavePending?.invoke(roomId, changes)?.let { return it }
        if (failPending) return false
        pending = changes
        return true
    }

    override fun clearPending(roomId: String): Boolean {
        if (failClearPending) return false
        pending = null
        return true
    }
}
