package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the default contract of [MessageStore] and [PagedMessageStore] with
 * minimal in-memory implementations that override only the abstract operations.
 */
class MessageStoreDefaultsCoverageTest {

    private fun msg(
        id: String,
        isMine: Boolean = false,
        isSystem: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = if (isMine || isSystem) null else "peer",
        imagePending: Boolean = false,
    ) = ChatMessage(
        id = id,
        text = "text $id",
        sentAtMillis = 1_000L,
        isMine = isMine,
        isSystem = isSystem,
        status = status,
        senderId = senderId,
        imagePending = imagePending,
    )

    private open class SimpleStore : MessageStore {
        val records = mutableMapOf<String, MutableList<ChatMessage>>()
        var loadError: Exception? = null
        var pendingList: List<ChatMessage>? = emptyList()
        var savePendingResult = false
        var clearPendingResult = true
        var cleared = 0

        override fun load(roomId: String): List<ChatMessage> {
            loadError?.let { throw it }
            return records[roomId].orEmpty()
        }

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            records[roomId] = messages.toMutableList()
            return true
        }

        override fun clear(): Boolean {
            cleared += 1
            records.clear()
            return true
        }

        override fun loadPending(roomId: String): List<ChatMessage>? = pendingList
        var savedPending: Pair<String, List<ChatMessage>>? = null

        override fun savePending(roomId: String, messages: List<ChatMessage>): Boolean {
            savedPending = roomId to messages
            return savePendingResult
        }
        override fun clearPending(roomId: String): Boolean = clearPendingResult
    }

    private class DefaultPagedStore :
        SimpleStore(),
        PagedMessageStore {
        override var supportsPaging: Boolean = true
        var openResult: HistoryLoad? = null
        var upsertCalls = 0
        var upsertResult = true
        var lastOpenLimit: Int = -1
        var lastMarkAllReadCalls = 0

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            lastOpenLimit = limit
            openResult?.let { return it }
            val all = records[roomId].orEmpty()
            return HistoryLoad.Loaded(all, totalCount = all.size)
        }

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad = HistoryLoad.Empty
        override fun findById(roomId: String, id: String): ChatMessage? = records[roomId]?.firstOrNull { it.id == id }

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            upsertCalls += 1
            if (!upsertResult) return false
            val list = records.getOrPut(roomId) { mutableListOf() }
            messages.forEach { message ->
                val index = list.indexOfFirst { it.id == message.id }
                if (index >= 0) list[index] = message else list.add(message)
            }
            return true
        }

        override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
            records[roomId]?.removeAll { it.id in ids }
            return true
        }

        override fun markAllRead(roomId: String): Boolean {
            lastMarkAllReadCalls += 1
            return true
        }

        override fun findRetryableMine(
            roomId: String,
            sinceMillis: Long,
            recipientKey: String?,
        ): List<ChatMessage> = records[roomId].orEmpty().filter { it.isMine }
    }

    @Test
    fun `pagedStoreOrNull returns only paged stores that support paging`() {
        val paged = DefaultPagedStore()
        val snapshotAdapter = DefaultPagedStore().apply { supportsPaging = false }
        val plain = SimpleStore()

        assertEquals(paged, paged.pagedStoreOrNull)
        assertNull(snapshotAdapter.pagedStoreOrNull)
        assertNull(plain.pagedStoreOrNull)
        assertTrue(paged.supportsPaging)
    }

    @Test
    fun `markRead default skips empty id sets and unreadable records`() {
        val store = DefaultPagedStore().apply {
            records["room-a"] = mutableListOf(
                msg("mine", isMine = true, status = MessageStatus.Delivered),
                msg("system", isSystem = true, status = MessageStatus.Delivered),
                msg("already-read", status = MessageStatus.Read),
                msg("incomplete", imagePending = true),
            )
        }

        assertTrue(store.markRead("room-a", emptySet()))
        assertTrue(store.markRead("room-a", setOf("missing", "mine", "system", "already-read", "incomplete")))
        assertEquals(0, store.upsertCalls)
        assertEquals(MessageStatus.Delivered, store.findById("room-a", "mine")?.status)
    }

    @Test
    fun `markRead default marks only complete incoming records and propagates write failure`() {
        val store = DefaultPagedStore().apply {
            records["room-a"] = mutableListOf(
                msg("complete"),
                msg("mine", isMine = true),
            )
        }

        assertTrue(store.markRead("room-a", setOf("complete", "mine")))
        assertEquals(MessageStatus.Read, store.findById("room-a", "complete")?.status)
        assertEquals(MessageStatus.Delivered, store.findById("room-a", "mine")?.status)

        store.records["room-a"] = mutableListOf(msg("other"))
        store.upsertResult = false
        assertFalse(store.markRead("room-a", setOf("other")))
    }

    @Test
    fun `findReadReceiptTargets scans with full page limit and filters eligible read rows`() {
        val store = DefaultPagedStore().apply {
            records["room-a"] = mutableListOf(
                msg("read-valid", status = MessageStatus.Read, senderId = "peer"),
                msg("read-blank-sender", status = MessageStatus.Read, senderId = " "),
                msg("read-null-sender", status = MessageStatus.Read, senderId = null),
                msg("read-mine", status = MessageStatus.Read, isMine = true),
                msg("read-system", status = MessageStatus.Read, isSystem = true),
                msg("read-incomplete", status = MessageStatus.Read, imagePending = true),
                msg("delivered", status = MessageStatus.Delivered),
            )
        }

        val targets = store.findReadReceiptTargets("room-a")

        assertEquals(listOf("read-valid" to "peer"), targets)
        assertEquals(PagedMessageStore.READ_RECEIPT_SCAN_PAGE, store.lastOpenLimit)
    }

    @Test
    fun `findReadReceiptTargets returns empty list when opening the room fails`() {
        val store = DefaultPagedStore().apply { openResult = HistoryLoad.Error }

        assertTrue(store.findReadReceiptTargets("room-a").isEmpty())
        assertEquals(PagedMessageStore.READ_RECEIPT_SCAN_PAGE, store.lastOpenLimit)
    }

    @Test
    fun `unreadCount default is null and loaded computes unread incoming records`() {
        val store = DefaultPagedStore()
        assertNull(store.unreadCount("room-a"))

        val loaded = HistoryLoad.Loaded(
            messages = listOf(
                msg("u1"),
                msg("u2", imagePending = true),
                msg("r", status = MessageStatus.Read),
                msg("mine", isMine = true),
                msg("sys", isSystem = true),
            ),
        )
        assertEquals(2, loaded.unreadCount)
        assertTrue(loaded.messages.any { it.hasIncompleteImage })
    }

    @Test
    fun `loadOutcome distinguishes empty loaded and error results`() {
        val store = SimpleStore()
        assertEquals(HistoryLoad.Empty, store.loadOutcome("room-a"))

        store.records["room-a"] = mutableListOf(msg("m1"))
        val loaded = store.loadOutcome("room-a") as HistoryLoad.Loaded
        assertEquals(listOf("m1"), loaded.messages.map { it.id })
        assertEquals(1, loaded.unreadCount)

        store.loadError = IllegalStateException("disk failure")
        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
    }

    @Test
    fun `loadOutcome propagates cancellation`() {
        val store = SimpleStore().apply { loadError = CancellationException("cancelled") }

        val error = runCatching { store.loadOutcome("room-a") }.exceptionOrNull()
        assertTrue(error is CancellationException)
    }

    @Test
    fun `pending defaults bridge loadPending and savePending`() {
        val store = SimpleStore()
        assertTrue(store.loadPending("room-a").orEmpty().isEmpty())
        assertFalse(store.savePending("room-a", listOf(msg("p1"))))
        assertTrue(store.clearPending("room-a"))

        store.pendingList = listOf(msg("p1"))
        assertEquals(listOf("p1"), store.loadPendingChanges("room-a")?.messages?.map { it.id })
        store.savePendingResult = true
        assertTrue(store.savePendingChanges("room-a", PendingChanges(messages = listOf(msg("p2")))))
        assertEquals("room-a" to listOf(msg("p2")), store.savedPending)
        store.savePendingResult = false
        assertFalse(store.savePendingChanges("room-a", PendingChanges()))

        store.pendingList = null
        assertNull(store.loadPendingChanges("room-a"))
        store.clearPendingResult = false
        assertFalse(store.clearPending("room-a"))
        assertNull(store.loadPending("room-a"))
    }
}
