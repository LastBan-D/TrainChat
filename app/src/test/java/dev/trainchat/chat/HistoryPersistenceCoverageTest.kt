package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.test.installMainDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct behavioural coverage of [HistoryPersistence]: pending overlays, room
 * switching, activation, paging, flush/clear and unread bookkeeping.
 */
@Suppress("LargeClass")
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class HistoryPersistenceCoverageTest {

    private fun msg(
        id: String,
        isMine: Boolean = false,
        isSystem: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        sentAtMillis: Long = 1_000L,
        senderId: String? = if (isMine || isSystem) null else "peer",
        imageBase64: String? = null,
        imagePending: Boolean = false,
        reactionKeys: List<String> = emptyList(),
        reactions: Map<String, Int> = emptyMap(),
    ) = ChatMessage(
        id = id,
        text = "message $id",
        sentAtMillis = sentAtMillis,
        isMine = isMine,
        isSystem = isSystem,
        status = status,
        senderId = senderId,
        imageBase64 = imageBase64,
        imagePending = imagePending,
        reactionKeys = reactionKeys,
        reactions = reactions,
    )

    private open class CoverageStore :
        PagedMessageStore,
        StoredUnreadMetadata {
        override var supportsPaging: Boolean = true
        val records = mutableMapOf<String, MutableList<ChatMessage>>()
        var pending: PendingChanges = PendingChanges()
        var pendingReadable: Boolean = true
        var failLoad: Boolean = false
        var failSave: Boolean = false
        var failClear: Boolean = false
        var failOpen: Boolean = false
        var failOlder: Boolean = false
        var failUpsert: Boolean = false
        var failDelete: Boolean = false
        var failMarkAllRead: Boolean = false
        var failMarkRead: Boolean = false
        var failSavePending: Boolean = false
        var failClearPending: Boolean = false
        var loadOutcomeOverride: HistoryLoad? = null
        var openOutcomeOverride: HistoryLoad? = null
        var olderOutcomeOverride: HistoryLoad? = null
        var hasOlder: Boolean = false
        var oldestCursor: Long? = null
        var totalCountOverride: Int? = null
        var unreadCountOverride: Int? = null
        var unreadIncompleteOverride: Int? = null
        var openCalls = 0
        var loadOlderCalls = 0
        var saveCalls = 0
        var clearCalls = 0
        var onSave: ((String, List<ChatMessage>) -> Unit)? = null

        @Volatile
        var onBeforeUpsert: (() -> Unit)? = null

        fun seed(room: String, vararg messages: ChatMessage) {
            records.getOrPut(room) { mutableListOf() }.addAll(messages)
        }

        fun failActivation() {
            loadOutcomeOverride = HistoryLoad.Error
            openOutcomeOverride = HistoryLoad.Error
        }

        fun stored(room: String): List<ChatMessage> = records[room].orEmpty()

        override fun load(roomId: String): List<ChatMessage> {
            if (failLoad) throw IllegalStateException("load failed")
            return records[roomId].orEmpty()
        }

        override fun loadOutcome(roomId: String): HistoryLoad {
            loadOutcomeOverride?.let { return it }
            if (failLoad) throw IllegalStateException("loadOutcome failed")
            val all = records[roomId].orEmpty()
            return if (all.isEmpty()) HistoryLoad.Empty else HistoryLoad.Loaded(all)
        }

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            saveCalls += 1
            if (failSave) throw IllegalStateException("save failed")
            records[roomId] = messages.toMutableList()
            onSave?.invoke(roomId, messages)
            return true
        }

        override fun clear(): Boolean {
            clearCalls += 1
            if (failClear) throw IllegalStateException("clear failed")
            records.clear()
            return true
        }

        override fun loadPendingChanges(roomId: String): PendingChanges? {
            if (!pendingReadable) throw IllegalStateException("pending unreadable")
            return pending
        }

        override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
            if (failSavePending) throw IllegalStateException("pending save failed")
            pending = changes
            return true
        }

        override fun clearPending(roomId: String): Boolean {
            if (failClearPending) throw IllegalStateException("pending clear failed")
            pending = PendingChanges()
            return true
        }

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            openCalls += 1
            if (failOpen) throw IllegalStateException("open failed")
            openOutcomeOverride?.let { return it }
            val all = records[roomId].orEmpty()
            val page = all.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = oldestCursor ?: page.firstOrNull()?.sentAtMillis,
                hasOlder = hasOlder,
                totalCount = totalCountOverride ?: all.size,
                unreadCount = unreadCountOverride ?: page.count { !it.isMine && !it.isSystem && it.status != MessageStatus.Read },
            )
        }

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
            loadOlderCalls += 1
            if (failOlder) throw IllegalStateException("loadOlder failed")
            olderOutcomeOverride?.let { return it }
            val older = records[roomId].orEmpty().filter { it.sentAtMillis < beforeCursor }
            val page = older.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = page.firstOrNull()?.sentAtMillis,
                hasOlder = false,
                totalCount = totalCountOverride ?: records[roomId].orEmpty().size,
            )
        }

        override fun findById(roomId: String, id: String): ChatMessage? = records[roomId]?.firstOrNull { it.id == id }

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            onBeforeUpsert?.invoke()
            if (failUpsert) throw IllegalStateException("upsert failed")
            val list = records.getOrPut(roomId) { mutableListOf() }
            messages.forEach { message ->
                val index = list.indexOfFirst { it.id == message.id }
                if (index >= 0) list[index] = message else list.add(message)
            }
            return true
        }

        override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
            if (failDelete) throw IllegalStateException("delete failed")
            records[roomId]?.removeAll { it.id in ids }
            return true
        }

        override fun markAllRead(roomId: String): Boolean {
            if (failMarkAllRead) throw IllegalStateException("markAllRead failed")
            records[roomId]?.replaceAll { message ->
                val readable = !message.isMine && !message.isSystem && message.status != MessageStatus.Read
                if (readable && !message.hasIncompleteImage) {
                    message.copy(status = MessageStatus.Read)
                } else {
                    message
                }
            }
            return true
        }

        override fun markRead(roomId: String, ids: Set<String>): Boolean {
            if (failMarkRead) throw IllegalStateException("markRead failed")
            return super.markRead(roomId, ids)
        }

        override fun findRetryableMine(
            roomId: String,
            sinceMillis: Long,
            recipientKey: String?,
        ): List<ChatMessage> = records[roomId].orEmpty().filter { it.isMine }

        override fun unreadCount(roomId: String): Int? = unreadCountOverride

        override fun unreadIncompleteCount(roomId: String): Int? = unreadIncompleteOverride
    }

    private class RecordingHost(
        val messages: MutableStateFlow<List<ChatMessage>>,
    ) : HistoryPersistence.Host {
        private val stateLock = kotlinx.coroutines.sync.Mutex()
        var stateLockGate: (suspend () -> Unit)? = null
        var roomSwitched: String? = null
        var historyLoaded: List<ChatMessage>? = null
        var pagedLoaded: List<ChatMessage>? = null
        var lastPagedCursor: Long? = null
        var lastPagedHasOlder: Boolean? = null
        var lastPagedTotal: Int? = null
        var lastPagedUnread: Int? = null
        val loadErrors = mutableListOf<String>()
        var clearedCount = 0
        var revisionChanges = 0

        @Volatile
        var revisionValue = 0L

        override fun onRoomSwitched(room: String) {
            roomSwitched = room
            messages.value = emptyList()
        }

        override fun onHistoryLoaded(loaded: List<ChatMessage>): List<ChatMessage> {
            historyLoaded = loaded
            messages.value = loaded
            return loaded
        }

        override fun onPagedHistoryLoaded(
            loaded: List<ChatMessage>,
            oldestCursor: Long?,
            hasOlder: Boolean,
            totalCount: Int,
            unreadCount: Int,
        ): List<ChatMessage> {
            pagedLoaded = loaded
            lastPagedCursor = oldestCursor
            lastPagedHasOlder = hasOlder
            lastPagedTotal = totalCount
            lastPagedUnread = unreadCount
            messages.value = loaded
            return loaded
        }

        override fun onLoadError(room: String) {
            loadErrors += room
        }

        override fun onHistoryCleared() {
            clearedCount += 1
            messages.value = emptyList()
        }

        override suspend fun <T> withStateLock(block: suspend () -> T): T = stateLock.withLock {
            stateLockGate?.invoke()
            block()
        }

        override fun onHistoryRevisionChanged() {
            revisionChanges += 1
            revisionValue += 1
        }

        override fun currentHistoryRevision(): Long = revisionValue
    }

    private class Harness(
        val testScope: TestScope,
        val store: CoverageStore,
        val scope: CoroutineScope,
        val messages: MutableStateFlow<List<ChatMessage>>,
        val host: RecordingHost,
        val persistence: HistoryPersistence,
    ) {
        suspend fun activate(room: String = "room-a") {
            persistence.switchRoom(room)
            persistence.activateRoom()
            testScope.runCurrent()
        }

        fun dispose() {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.harness(
        store: CoverageStore = CoverageStore(),
        connected: Boolean = true,
        expectedRoom: (() -> String?)? = null,
        persistDebounceMs: Long = 0L,
        activationGate: (suspend () -> Unit)? = null,
        startDebounce: Boolean = false,
    ): Harness {
        val dispatcher = installMainDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        val host = RecordingHost(messages)
        val persistence = HistoryPersistence(
            store = store,
            scope = scope,
            messages = messages,
            storageDispatcher = dispatcher,
            isConnected = { connected },
            expectedRoom = expectedRoom,
            persistDebounceMs = persistDebounceMs,
            host = host,
            activationGate = activationGate,
        )
        if (startDebounce) persistence.start()
        return Harness(this, store, scope, messages, host, persistence)
    }

    // ---------- pending overlay persistence and merging ----------

    @Test
    fun `persistPending short-circuits without store or outside pending mode`() = runTest {
        val dispatcher = installMainDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        try {
            val persistence = HistoryPersistence(
                store = null,
                scope = scope,
                messages = messages,
                storageDispatcher = dispatcher,
                isConnected = { true },
                expectedRoom = null,
                persistDebounceMs = 0L,
                host = RecordingHost(messages),
            )
            assertTrue(persistence.persistPending("room-a", persistence.generation, listOf(msg("m1"))))
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }

        val h = harness()
        try {
            h.activate()
            assertFalse(h.persistence.isPendingMode())
            assertTrue(h.persistence.persistPending("room-a", h.persistence.generation, listOf(msg("m1"))))
            assertFalse(
                h.persistence.persistPending("room-a", h.persistence.generation, listOf(msg("m1")), requirePending = true),
            )
            assertTrue(h.host.pagedLoaded.orEmpty().isEmpty())
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `persistPending rejects stale generation wrong room and unreadable overlay`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            assertTrue(h.persistence.isPendingMode())

            assertFalse(h.persistence.persistPending("room-a", generation - 1, listOf(msg("m1"))))
            assertFalse(h.persistence.persistPending("room-b", generation, listOf(msg("m1"))))
            h.store.pendingReadable = false
            assertFalse(h.persistence.persistPending("room-a", generation, listOf(msg("m1"))))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `persistPending freezes legacy mark-all-read boundary and rejects upsert of tombstoned id`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            val a = msg("a")
            val b = msg("b")
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), markAllRead = true, upserts = listOf(a, b)))
            assertNull(h.store.pending.readIds)

            // Meeting a precise read action freezes the legacy boundary as explicit ids.
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), markReadIds = setOf("a")))
            assertEquals(setOf("a", "b"), h.store.pending.readIds)

            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), deletes = setOf("a")))
            assertFalse(
                "a tombstoned id must not be re-inserted by an upsert",
                h.persistence.persistPending("room-a", generation, emptyList(), upserts = listOf(a)),
            )
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), revivedIds = setOf("a")))
            assertTrue("a" !in h.store.pending.deletedIds)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `persistPending mergeOverBase preserves photo reactions and monotonic read state`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            val completedPhoto = msg(
                "photo",
                imageBase64 = "AAAA",
                status = MessageStatus.Read,
                reactions = mapOf("👍" to 2),
                reactionKeys = listOf("peer|photo|👍"),
            )
            assertTrue(h.persistence.persistPending("room-a", generation, listOf(completedPhoto)))

            val staleDuplicate = msg("photo", status = MessageStatus.Delivered)
            assertTrue(h.persistence.persistPending("room-a", generation, listOf(staleDuplicate)))
            val stored = h.store.pending.messages.single()
            assertEquals("AAAA", stored.imageBase64)
            assertFalse(stored.imagePending)
            assertEquals(MessageStatus.Read, stored.status)
            assertEquals(mapOf("👍" to 2), stored.reactions)
            assertEquals(listOf("peer|photo|👍"), stored.reactionKeys)

            val ownPhoto = msg("own-photo", isMine = true, imageBase64 = "BBBB")
            assertTrue(h.persistence.persistPending("room-a", generation, listOf(ownPhoto)))
            assertTrue(
                "own photo completion is owned by the sender and not merged from stale base",
                h.persistence.persistPending("room-a", generation, listOf(msg("own-photo", isMine = true))),
            )
            assertNull(h.store.pending.messages.first { it.id == "own-photo" }.imageBase64)

            assertEquals(
                MessageStatus.Read,
                h.persistence.mergeOverBase(
                    msg("read-base", status = MessageStatus.Read),
                    msg("read-base", status = MessageStatus.Delivered),
                ).status,
            )
            assertEquals(
                MessageStatus.Delivered,
                h.persistence.mergeOverBase(
                    msg("incomplete-base", status = MessageStatus.Read, imagePending = true),
                    msg("incomplete-base", status = MessageStatus.Delivered),
                ).status,
            )
            assertEquals(
                MessageStatus.Read,
                h.persistence.mergeOverBase(
                    msg("incomplete-base", status = MessageStatus.Read, imagePending = true),
                    msg("incomplete-base", status = MessageStatus.Read),
                ).status,
            )
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `persistPending authoritative upserts use stored base on paged stores`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            h.store.seed("room-a", msg("stored", imageBase64 = "AAAA", status = MessageStatus.Read))
            h.store.seed("room-a", msg("stored-reaction", reactions = mapOf("👍" to 2), reactionKeys = listOf("k1")))

            assertTrue(
                h.persistence.persistPending(
                    "room-a",
                    generation,
                    snapshot = listOf(msg("outsider")),
                    upserts = listOf(
                        msg("stored"),
                        msg("stored-reaction", reactions = emptyMap(), reactionKeys = emptyList()),
                    ),
                ),
            )
            assertEquals(
                listOf("stored", "stored-reaction"),
                h.store.pending.messages.map { it.id },
            )
            val stored = h.store.pending.messages.first { it.id == "stored" }
            assertEquals("AAAA", stored.imageBase64)
            assertEquals(MessageStatus.Read, stored.status)
            assertTrue(h.store.pending.messages.first { it.id == "stored-reaction" }.reactions.isEmpty())
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `persistPending tolerates failing pending saves and load errors`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            h.store.failSavePending = true
            assertFalse(h.persistence.persistPending("room-a", generation, listOf(msg("m1"))))
            h.store.failSavePending = false
            assertTrue(h.persistence.persistPending("room-a", generation, listOf(msg("m1"))))

            h.store.pendingReadable = false
            assertFalse(h.persistence.persistPending("room-a", generation, listOf(msg("m2"))))
            h.store.pendingReadable = true
            val change = msg("m2")
            assertTrue(h.persistence.persistPending("room-a", generation, listOf(msg("old")), upserts = listOf(change)))
            assertEquals(listOf(change), h.store.pending.messages)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `findPendingRecord respects generation room and pending mode`() = runTest {
        val h = harness()
        try {
            assertNull(h.persistence.findPendingRecord("room-a", 0, "m1"))
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            assertNull(h.persistence.findPendingRecord("room-b", generation, "m1"))
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), upserts = listOf(msg("m1"))))
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), deletes = setOf("gone")))

            assertEquals("m1", h.persistence.findPendingRecord("room-a", generation, "m1")?.message?.id)
            assertTrue(h.persistence.findPendingRecord("room-a", generation, "gone")?.deleted == true)
            assertNull(h.persistence.findPendingRecord("room-a", generation, "missing")?.message)

            h.store.pendingReadable = false
            assertEquals(
                HistoryPersistence.PendingRecordState(null, false),
                h.persistence.findPendingRecord("room-a", generation, "m1"),
            )
        } finally {
            h.dispose()
        }
    }

    // ---------- deleteFromInactiveRoom ----------

    @Test
    fun `deleteFromInactiveRoom with paged store updates existing tombstone or deletes stored row`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), deletes = setOf("m2"), upserts = listOf(msg("m1"))))
            assertTrue(h.persistence.deleteFromInactiveRoom("room-a", "m1"))
            assertEquals(setOf("m1", "m2"), h.store.pending.deletedIds)
            assertTrue(h.store.pending.messages.isEmpty())

            h.store.pending = PendingChanges()
            h.store.seed("room-a", msg("stored"))
            assertTrue(h.persistence.deleteFromInactiveRoom("room-a", "stored"))
            assertNull(h.store.findById("room-a", "stored"))

            h.store.seed("room-a", msg("fail-delete"))
            h.store.failDelete = true
            assertTrue(h.persistence.deleteFromInactiveRoom("room-a", "fail-delete"))
            assertEquals(setOf("fail-delete"), h.store.pending.deletedIds)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `deleteFromInactiveRoom with paged store reports overlay failures`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), upserts = listOf(msg("m1"))))
            h.store.failSavePending = true
            assertFalse(h.persistence.deleteFromInactiveRoom("room-a", "m1"))

            h.store.failSavePending = false
            h.store.pendingReadable = false
            assertFalse(h.persistence.deleteFromInactiveRoom("room-a", "m1"))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `deleteFromInactiveRoom with snapshot store tombstones pending messages and prunes snapshot`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            assertTrue(h.persistence.persistPending("room-a", generation, listOf(msg("m1"))))
            h.store.loadOutcomeOverride = null
            h.store.seed("room-a", msg("m1"), msg("m2"))

            assertTrue(h.persistence.deleteFromInactiveRoom("room-a", "m1"))
            assertEquals(setOf("m1"), h.store.pending.deletedIds)
            assertEquals(listOf("m2"), h.store.stored("room-a").map { it.id })

            h.store.failSavePending = true
            assertFalse(h.persistence.deleteFromInactiveRoom("room-a", "m2"))
            h.store.failSavePending = false
            h.store.pendingReadable = false
            assertFalse(h.persistence.deleteFromInactiveRoom("room-a", "m2"))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `deleteFromInactiveRoom with snapshot store handles loaded empty and error outcomes`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.activate()
            h.store.seed("room-a", msg("m1"), msg("m2"))
            assertTrue(h.persistence.deleteFromInactiveRoom("room-a", "m1"))
            assertEquals(listOf("m2"), h.store.stored("room-a").map { it.id })
            assertTrue("deleting an already absent id succeeds", h.persistence.deleteFromInactiveRoom("room-a", "m1"))

            h.store.loadOutcomeOverride = HistoryLoad.Empty
            assertTrue(h.persistence.deleteFromInactiveRoom("room-a", "m2"))
            h.store.failActivation()
            assertFalse(h.persistence.deleteFromInactiveRoom("room-a", "m2"))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `deleteFromInactiveRoom returns true when there is no store`() = runTest {
        val dispatcher = installMainDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        try {
            val persistence = HistoryPersistence(
                store = null,
                scope = scope,
                messages = messages,
                storageDispatcher = dispatcher,
                isConnected = { true },
                expectedRoom = null,
                persistDebounceMs = 0L,
                host = RecordingHost(messages),
            )
            assertTrue(persistence.deleteFromInactiveRoom("room-a", "m1"))
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    // ---------- paged commits and read persistence ----------

    @Test
    fun `commitPaged guards snapshot stores stale generation and readiness`() = runTest {
        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.activate()
            assertTrue(snapshot.persistence.commitPaged("room-a", snapshot.persistence.generation, listOf(msg("m1")), emptySet()))
            assertTrue(snapshot.store.stored("room-a").isEmpty())
        } finally {
            snapshot.dispose()
        }

        val h = harness(expectedRoom = { "room-b" })
        try {
            h.activate()
            val generation = h.persistence.generation
            assertFalse(h.persistence.commitPaged("room-a", generation - 1, listOf(msg("m1")), emptySet()))
            assertFalse(h.persistence.commitPaged("room-b", generation, listOf(msg("m1")), emptySet()))
            assertFalse(
                "expected room mismatch blocks writes",
                h.persistence.commitPaged("room-a", generation, listOf(msg("m1")), emptySet()),
            )
            assertTrue(h.store.stored("room-a").isEmpty())
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `commitPaged writes upserts and deletes and reports store failures`() = runTest {
        val h = harness()
        try {
            h.activate()
            val generation = h.persistence.generation
            assertTrue(h.persistence.commitPaged("room-a", generation, listOf(msg("m1"), msg("m2")), emptySet()))
            assertEquals(listOf("m1", "m2"), h.store.stored("room-a").map { it.id })

            assertTrue(h.persistence.commitPaged("room-a", generation, emptyList(), setOf("m1")))
            assertEquals(listOf("m2"), h.store.stored("room-a").map { it.id })

            h.store.failUpsert = true
            assertFalse(h.persistence.commitPaged("room-a", generation, listOf(msg("m3")), emptySet()))
            h.store.failUpsert = false
            h.store.failDelete = true
            assertFalse(h.persistence.commitPaged("room-a", generation, emptyList(), setOf("m2")))
            h.store.failDelete = false
            assertTrue(h.persistence.commitPaged("room-a", generation, emptyList(), emptySet()))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `markReadPaged and markAllReadPaged guard non-paged stale generation readiness and failures`() = runTest {
        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.activate()
            assertFalse(snapshot.persistence.markReadPaged("room-a", snapshot.persistence.generation, setOf("m1")))
            assertFalse(snapshot.persistence.markAllReadPaged("room-a", snapshot.persistence.generation))
        } finally {
            snapshot.dispose()
        }

        val h = harness(expectedRoom = { "room-a" })
        try {
            h.activate()
            val generation = h.persistence.generation
            assertFalse(h.persistence.markReadPaged("room-a", generation - 1, setOf("m1")))
            assertFalse(h.persistence.markAllReadPaged("room-b", generation))
            h.store.seed("room-a", msg("m1"), msg("m2", imagePending = true), msg("m3", isMine = true))

            h.store.failMarkRead = true
            assertFalse(h.persistence.markReadPaged("room-a", generation, setOf("m1")))
            h.store.failMarkRead = false
            assertTrue(h.persistence.markReadPaged("room-a", generation, setOf("m1", "m2", "m3")))
            assertEquals(MessageStatus.Read, h.store.findById("room-a", "m1")?.status)
            assertEquals(MessageStatus.Delivered, h.store.findById("room-a", "m2")?.status)

            h.store.failMarkAllRead = true
            assertFalse(h.persistence.markAllReadPaged("room-a", generation))
            h.store.failMarkAllRead = false
            assertTrue(h.persistence.markAllReadPaged("room-a", generation))
            assertEquals(MessageStatus.Delivered, h.store.findById("room-a", "m2")?.status)

            val blocked = harness(expectedRoom = { "other" })
            try {
                blocked.activate()
                assertFalse(blocked.persistence.markReadPaged("room-a", blocked.persistence.generation, setOf("m1")))
                assertFalse(blocked.persistence.markAllReadPaged("room-a", blocked.persistence.generation))
            } finally {
                blocked.dispose()
            }
        } finally {
            h.dispose()
        }
    }

    // ---------- switchRoom and snapshot save loop ----------

    @Test
    fun `switchRoom trims blank ids skips activation when disconnected and resolves switch issue`() = runTest {
        val disconnected = harness(connected = false)
        try {
            disconnected.persistence.switchRoom("   ")
            assertNull(disconnected.persistence.room.value)
            assertEquals(0, disconnected.persistence.generation)

            disconnected.persistence.switchRoom("  room-a  ")
            assertEquals("room-a", disconnected.persistence.room.value)
            assertEquals(1, disconnected.persistence.generation)
            assertEquals(0, disconnected.store.openCalls)
        } finally {
            disconnected.dispose()
        }

        val h = harness()
        try {
            h.store.supportsPaging = false
            h.activate()
            h.store.failSave = true
            h.messages.value = listOf(msg("m1"))
            h.persistence.switchRoom("room-b")
            assertEquals(HistoryIssue.Switch, h.persistence.issue.value)

            h.store.failSave = false
            h.persistence.switchRoom("room-a")
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertEquals("room-a", h.persistence.room.value)
        } finally {
            h.dispose()
        }
    }

    @Test(timeout = 15_000)
    fun `clear queued behind state lock preserves switch and clear failures stay recoverable`() = runTest {
        val h = harness()
        try {
            h.activate()
            var gateArmed = true
            h.host.stateLockGate = {
                if (gateArmed) {
                    gateArmed = false
                    h.testScope.launch { h.persistence.clear() }
                }
            }
            h.persistence.switchRoom("room-b")
            h.testScope.runCurrent()
            assertEquals("room-b", h.persistence.room.value)
            assertFalse(h.persistence.isPendingMode())

            h.store.failClear = true
            h.persistence.clear()
            h.testScope.runCurrent()
            h.host.stateLockGate = null
            assertEquals(HistoryIssue.Clear, h.persistence.issue.value)
            val generationBefore = h.persistence.generation
            h.persistence.switchRoom("room-c")
            assertEquals(generationBefore, h.persistence.generation)
            assertEquals("room-b", h.persistence.room.value)
            assertEquals(HistoryIssue.Clear, h.persistence.issue.value)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `saveSnapshotAndSwitch retries while window changes and clears pending overlay`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.store.pending = PendingChanges(messages = listOf(msg("pending")))
            h.store.failSave = true
            h.activate()
            val generation = h.persistence.generation
            assertTrue(h.persistence.isPendingMode())
            h.store.failSave = false
            h.messages.value = listOf(msg("first"))

            var injected = false
            h.store.onSave = { _, _ ->
                if (!injected) {
                    injected = true
                    h.messages.value = listOf(msg("first"), msg("second"))
                }
            }
            h.persistence.switchRoom("room-b")
            h.testScope.runCurrent()

            assertEquals("room-b", h.persistence.room.value)
            assertEquals(generation + 1, h.persistence.generation)
            assertEquals(listOf("first", "second"), h.store.stored("room-a").map { it.id })
            assertEquals("room-b", h.host.roomSwitched)
            assertTrue(h.store.pending.messages.isEmpty())
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `saveSnapshotAndSwitch commits empty snapshot under state lock`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.activate()
            assertEquals(0, h.store.saveCalls)
            h.persistence.switchRoom("room-b")
            assertEquals("room-b", h.persistence.room.value)
            assertEquals(0, h.store.saveCalls)
        } finally {
            h.dispose()
        }
    }

    @Test(timeout = 15_000)
    fun `clear requested from state lock is ordered after room switch`() = runTest {
        val h = harness()
        try {
            h.activate()
            var armed = true
            h.host.stateLockGate = {
                if (armed) {
                    armed = false
                    h.testScope.launch { h.persistence.clear() }
                }
            }
            h.persistence.switchRoom("room-b")
            h.testScope.runCurrent()
            assertEquals("room-b", h.persistence.room.value)
            assertNull(h.persistence.issue.value)

            val fresh = harness()
            try {
                var freshArmed = true
                fresh.host.stateLockGate = {
                    if (freshArmed) {
                        freshArmed = false
                        fresh.testScope.launch { fresh.persistence.clear() }
                    }
                }
                fresh.persistence.switchRoom("room-a")
                fresh.testScope.runCurrent()
                assertEquals("room-a", fresh.persistence.room.value)
            } finally {
                fresh.dispose()
            }
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `start debounce collector skips missing room unreadable empty snapshot and load-failed writes`() = runTest {
        val h = harness(
            store = CoverageStore().apply { supportsPaging = false },
            persistDebounceMs = 0L,
            startDebounce = true,
        )
        try {
            h.messages.value = listOf(msg("before-room"))
            h.testScope.runCurrent()
            assertTrue("no room yet, nothing persisted", h.store.stored("room-a").isEmpty())

            h.activate()
            h.testScope.runCurrent()
            assertEquals("empty snapshot with non-loaded read is skipped", 0, h.store.saveCalls)
        } finally {
            h.dispose()
        }

        val failed = harness(
            store = CoverageStore().apply { supportsPaging = false },
            persistDebounceMs = 0L,
            startDebounce = true,
        )
        try {
            failed.store.failActivation()
            failed.activate()
            assertEquals(0, failed.store.saveCalls)

            failed.messages.value = listOf(msg("after-load-failure"))
            failed.testScope.runCurrent()
            assertEquals("load-failed pending mode suppresses debounce writes", 0, failed.store.saveCalls)
            assertTrue(failed.store.stored("room-a").isEmpty())
        } finally {
            failed.dispose()
        }
    }

    // ---------- activateRoom and publication ----------

    @Test
    fun `activateRoom is a no-op without store room loaded expected room or clear issue`() = runTest {
        val dispatcher = installMainDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        try {
            val persistence = HistoryPersistence(
                store = null,
                scope = scope,
                messages = messages,
                storageDispatcher = dispatcher,
                isConnected = { true },
                expectedRoom = null,
                persistDebounceMs = 0L,
                host = RecordingHost(messages),
            )
            persistence.activateRoom()
            assertNull(persistence.issue.value)
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }

        val h = harness(expectedRoom = { "other" })
        try {
            h.persistence.switchRoom("room-a")
            h.persistence.activateRoom()
            h.testScope.runCurrent()
            assertEquals(0, h.store.openCalls)

            h.persistence.clear()
            h.testScope.runCurrent()
            h.persistence.activateRoom()
            assertEquals(0, h.store.openCalls)
        } finally {
            h.dispose()
        }

        val loaded = harness()
        try {
            loaded.activate()
            val opens = loaded.store.openCalls
            loaded.persistence.activateRoom()
            loaded.testScope.runCurrent()
            assertEquals(opens, loaded.store.openCalls)
        } finally {
            loaded.dispose()
        }
    }

    @Test
    fun `activateRoom enters pending read-failure mode on error unsupported or unreadable overlay`() = runTest {
        val paged = harness()
        try {
            paged.store.failActivation()
            paged.activate()
            assertTrue(paged.persistence.isPendingMode())
            assertEquals(HistoryIssue.Read, paged.persistence.issue.value)
            assertEquals(listOf("room-a"), paged.host.loadErrors)
        } finally {
            paged.dispose()
        }

        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.store.loadOutcomeOverride = HistoryLoad.Unsupported(3)
            snapshot.activate()
            assertTrue(snapshot.persistence.isPendingMode())
            assertEquals(HistoryIssue.Read, snapshot.persistence.issue.value)
        } finally {
            snapshot.dispose()
        }

        val noOverlay = harness()
        try {
            noOverlay.store.openOutcomeOverride = HistoryLoad.Error
            noOverlay.store.pendingReadable = false
            noOverlay.activate()
            assertTrue(noOverlay.persistence.isPendingMode())
            assertTrue(noOverlay.host.historyLoaded.orEmpty().isEmpty())
        } finally {
            noOverlay.dispose()
        }
    }

    @Test
    fun `activateRoom paged publication merges overlay and settles pending into store`() = runTest {
        val h = harness()
        try {
            h.store.seed(
                "room-a",
                msg("s1"),
                msg("s2", status = MessageStatus.Read),
                msg("s3", imagePending = true),
            )
            h.store.hasOlder = true
            h.store.oldestCursor = 1_000L
            h.store.totalCountOverride = 5
            h.store.unreadCountOverride = 2
            h.store.unreadIncompleteOverride = 1
            h.store.pending = PendingChanges(
                messages = listOf(msg("p1"), msg("s1", status = MessageStatus.Read)),
                deletedIds = setOf("s2"),
                markAllRead = true,
                readIds = setOf("s1"),
            )

            h.activate()

            assertEquals(
                listOf("s1", "s3", "p1"),
                h.host.pagedLoaded?.map { it.id },
            )
            assertEquals(5, h.host.lastPagedTotal)
            assertEquals(2, h.host.lastPagedUnread)
            assertEquals(1_000L, h.host.lastPagedCursor)
            assertEquals(true, h.host.lastPagedHasOlder)
            assertTrue(h.host.revisionChanges > 0)
            assertEquals(PendingChanges(), h.store.pending)
            assertEquals(MessageStatus.Read, h.store.findById("room-a", "s1")?.status)
            assertNull(h.store.findById("room-a", "s2"))
            assertNotNull(h.store.findById("room-a", "p1"))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `activateRoom snapshot publication merges pending and flags migration pending`() = runTest {
        val h = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            val loaded = HistoryLoad.Loaded(
                messages = listOf(msg("s1"), msg("s2")),
                migrationPending = true,
            )
            h.store.loadOutcomeOverride = loaded
            h.store.pending = PendingChanges(messages = listOf(msg("p1")), deletedIds = setOf("s2"))

            h.activate()

            assertEquals(listOf("s1", "p1"), h.host.historyLoaded?.map { it.id })
            assertNull(h.persistence.issue.value)
            assertFalse(h.persistence.isPendingMode())
            assertTrue(h.store.saveCalls > 0)
            assertEquals(listOf("s1", "p1"), h.store.stored("room-a").map { it.id })
            assertEquals(PendingChanges(), h.store.pending)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `activateRoom respects generation changes across the activation gate`() = runTest {
        var armed = true
        lateinit var h: Harness
        h = harness(activationGate = {
            if (armed) {
                armed = false
                h.store.failClear = true
                h.persistence.clear()
            }
        })
        try {
            h.activate()
            assertNull(h.host.pagedLoaded)
            assertEquals(HistoryIssue.Clear, h.persistence.issue.value)
        } finally {
            h.dispose()
        }
    }

    // ---------- older pages ----------

    @Test
    fun `loadOlderPage guards missing store paging stale generation and read failures`() = runTest {
        val dispatcher = installMainDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        try {
            val persistence = HistoryPersistence(
                store = null,
                scope = scope,
                messages = messages,
                storageDispatcher = dispatcher,
                isConnected = { true },
                expectedRoom = null,
                persistDebounceMs = 0L,
                host = RecordingHost(messages),
            )
            assertEquals(HistoryLoad.Empty, persistence.loadOlderPage("room-a", 0, 100L, 10))
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
        }

        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.activate()
            assertEquals(HistoryLoad.Empty, snapshot.persistence.loadOlderPage("room-a", snapshot.persistence.generation, 100L, 10))
        } finally {
            snapshot.dispose()
        }

        val h = harness()
        try {
            h.activate()
            val generation = h.persistence.generation
            assertEquals(HistoryLoad.Empty, h.persistence.loadOlderPage("room-a", generation - 1, 100L, 10))
            assertEquals(HistoryLoad.Empty, h.persistence.loadOlderPage("room-b", generation, 100L, 10))
            h.store.failOlder = true
            assertEquals(HistoryLoad.Error, h.persistence.loadOlderPage("room-a", generation, 100L, 10))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `loadOlderPage applies pending overlay tombstones reads and totals`() = runTest {
        val h = harness()
        try {
            h.store.openOutcomeOverride = HistoryLoad.Error
            h.activate()
            val generation = h.persistence.generation
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("new", sentAtMillis = 400L)),
                oldestCursor = 400L,
                hasOlder = true,
                totalCount = 4,
            )
            h.store.olderOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(
                    msg("o1", sentAtMillis = 100L),
                    msg("o2", sentAtMillis = 200L),
                    msg("o3", sentAtMillis = 300L),
                ),
                oldestCursor = 100L,
                totalCount = 4,
            )
            h.store.pending = PendingChanges(
                messages = listOf(msg("p1"), msg("o1", status = MessageStatus.Read)),
                deletedIds = setOf("o2"),
                markAllRead = true,
                readIds = setOf("o1"),
            )

            val older = h.persistence.loadOlderPage("room-a", generation, 400L, 10) as HistoryLoad.Loaded
            assertEquals(listOf("o1", "o3"), older.messages.map { it.id })
            assertTrue(older.messages.all { it.status == MessageStatus.Read })
            assertEquals(4, older.totalCount)

            h.store.pending = PendingChanges()
            val clean = h.persistence.loadOlderPage("room-a", generation, 400L, 10) as HistoryLoad.Loaded
            assertEquals(3, clean.messages.size)
            assertEquals(MessageStatus.Delivered, clean.messages.first { it.id == "o1" }.status)

            h.store.pending = PendingChanges(deletedIds = setOf("o1"))
            h.store.pendingReadable = false
            assertEquals(HistoryLoad.Error, h.persistence.loadOlderPage("room-a", generation, 400L, 10))
        } finally {
            h.dispose()
        }
    }

    // ---------- requestFlush and flushNow ----------

    @Test
    fun `requestFlush short-circuits without room snapshot load-failed paged or inactive history`() = runTest {
        val h = harness()
        try {
            h.messages.value = listOf(msg("m1"))
            h.persistence.requestFlush()
            h.testScope.runCurrent()
            assertEquals(0, h.store.openCalls)

            h.activate()
            val failed = harness()
            try {
                failed.store.failActivation()
                failed.activate()
                assertTrue(failed.persistence.isPendingMode())
                failed.messages.value = listOf(msg("m1"))
                failed.persistence.requestFlush()
                failed.testScope.runCurrent()
                assertTrue("paged load failures already commit deltas", failed.store.pending.messages.isEmpty())
            } finally {
                failed.dispose()
            }
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `requestFlush writes a load-failed snapshot into the pending overlay`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.store.failActivation()
            h.activate()
            h.messages.value = listOf(msg("m1"))
            h.persistence.requestFlush()
            h.testScope.runCurrent()
            assertEquals(listOf("m1"), h.store.pending.messages.map { it.id })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `requestFlush skips stale or changed snapshots in load-failed mode`() = runTest {
        val h = harness()
        try {
            h.store.supportsPaging = false
            h.store.failActivation()
            h.activate()
            h.messages.value = listOf(msg("m1"))
            h.persistence.requestFlush()
            h.persistence.clear()
            h.testScope.runCurrent()
            assertTrue(h.store.pending.messages.isEmpty())
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `requestFlush settles paged pending overlay and persists snapshot store`() = runTest {
        val paged = harness()
        try {
            paged.store.pending = PendingChanges(messages = listOf(msg("p1")))
            paged.store.failUpsert = true
            paged.activate()
            paged.store.failUpsert = false
            assertTrue(paged.persistence.isPendingMode())
            paged.messages.value = listOf(msg("visible"))
            paged.persistence.requestFlush()
            paged.testScope.runCurrent()
            assertNotNull(paged.store.findById("room-a", "p1"))
            assertEquals(PendingChanges(), paged.store.pending)
        } finally {
            paged.dispose()
        }

        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.store.seed("room-a", msg("old"))
            snapshot.activate()
            snapshot.messages.value = listOf(msg("fresh"))
            snapshot.persistence.requestFlush()
            snapshot.testScope.runCurrent()
            assertEquals(listOf("fresh"), snapshot.store.stored("room-a").map { it.id })
        } finally {
            snapshot.dispose()
        }
    }

    @Test
    fun `flushNow guards inactive empty and settled rooms`() = runTest {
        val h = harness()
        try {
            h.persistence.flushNow()
            h.persistence.switchRoom("room-a")
            h.persistence.flushNow()
            assertEquals(0, h.store.openCalls)

            h.activate()
            val opens = h.store.openCalls
            h.persistence.flushNow()
            assertEquals(opens, h.store.openCalls)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `flushNow persists snapshot overlay and settles paged pending`() = runTest {
        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.store.pending = PendingChanges(messages = listOf(msg("p1")))
            snapshot.store.failSave = true
            snapshot.activate()
            snapshot.store.failSave = false
            snapshot.messages.value = listOf(msg("m1"))
            snapshot.persistence.flushNow()
            assertEquals(listOf("m1"), snapshot.store.stored("room-a").map { it.id })
            assertEquals(PendingChanges(), snapshot.store.pending)
            assertNull(snapshot.persistence.issue.value)
        } finally {
            snapshot.dispose()
        }

        val paged = harness()
        try {
            paged.store.pending = PendingChanges(messages = listOf(msg("p1")))
            paged.store.failUpsert = true
            paged.activate()
            paged.store.failUpsert = false
            paged.persistence.flushNow()
            assertNotNull(paged.store.findById("room-a", "p1"))
            assertEquals(PendingChanges(), paged.store.pending)
        } finally {
            paged.dispose()
        }
    }

    // ---------- settlePagedPending, flushPagedPendingLocked and migration ----------

    @Test
    fun `settlePagedPending reports unreadable pending and empty overlay`() = runTest {
        val h = harness()
        try {
            h.store.pendingReadable = false
            h.activate()
            assertTrue(h.persistence.isPendingMode())
            assertEquals(HistoryIssue.Read, h.persistence.issue.value)
        } finally {
            h.dispose()
        }

        val empty = harness()
        try {
            empty.activate()
            assertFalse(empty.persistence.isPendingMode())
            assertNull(empty.persistence.issue.value)
        } finally {
            empty.dispose()
        }
    }

    @Test
    fun `settlePagedPending migrates legacy paged room and publishes settled page`() = runTest {
        val h = harness()
        try {
            h.store.pending = PendingChanges(messages = listOf(msg("p1")))
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("legacy")),
                migrationPending = true,
            )
            h.activate()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)

            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("migrated")),
                oldestCursor = 1_000L,
                hasOlder = true,
                totalCount = 1,
            )
            h.persistence.flushNow()
            h.testScope.runCurrent()

            assertNull(h.persistence.issue.value)
            assertTrue(h.host.revisionChanges > 0)
            assertEquals(listOf("migrated", "p1"), h.host.pagedLoaded?.map { it.id })
            assertNotNull(h.store.findById("room-a", "p1"))
            assertEquals(PendingChanges(), h.store.pending)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `settlePagedPending keeps pending on failed migration retry`() = runTest {
        val h = harness()
        try {
            h.store.pending = PendingChanges(messages = listOf(msg("p1")))
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("legacy")),
                migrationPending = true,
            )
            h.activate()
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("legacy")),
                migrationPending = true,
            )
            h.persistence.flushNow()
            h.testScope.runCurrent()

            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(h.persistence.isPendingMode())
            assertEquals(listOf("p1"), h.store.pending.messages.map { it.id })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `flushPagedPendingLocked reports write and clear failures without losing overlay`() = runTest {
        val h = harness()
        try {
            h.store.pending = PendingChanges(messages = listOf(msg("p1")), deletedIds = setOf("d1"), markAllRead = true)
            h.store.failUpsert = true
            h.activate()
            h.store.failUpsert = false
            assertTrue(h.persistence.isPendingMode())

            h.store.failMarkAllRead = true
            h.persistence.flushNow()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(h.persistence.isPendingMode())
            h.store.failMarkAllRead = false

            h.store.failUpsert = true
            h.persistence.flushNow()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            h.store.failUpsert = false

            h.store.failDelete = true
            h.persistence.flushNow()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            h.store.failDelete = false

            h.store.failClearPending = true
            h.persistence.flushNow()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(h.persistence.isPendingMode())
            h.store.failClearPending = false

            h.persistence.flushNow()
            assertNull(h.persistence.issue.value)
            assertFalse(h.persistence.isPendingMode())
        } finally {
            h.dispose()
        }
    }

    // ---------- clear, retryClear, awaitRoomLoad ----------

    @Test
    fun `clear bumps generation cancels load and clears store while keeping connected room active`() = runTest {
        val h = harness(connected = true)
        try {
            h.activate()
            val generation = h.persistence.generation
            h.persistence.clear()
            h.testScope.runCurrent()

            assertEquals(generation + 1, h.persistence.generation)
            assertEquals(1, h.host.clearedCount)
            assertEquals(1, h.store.clearCalls)
            assertNull(h.persistence.issue.value)
            assertFalse(h.persistence.isPendingMode())
            assertTrue(h.host.messages.value.isEmpty())

            h.store.failClear = true
            h.persistence.clear()
            h.testScope.runCurrent()
            assertEquals(HistoryIssue.Clear, h.persistence.issue.value)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `retryClear re-runs clear only when clear issue is set`() = runTest {
        val h = harness()
        try {
            h.activate()
            h.persistence.retryClear()
            h.testScope.runCurrent()
            assertEquals(0, h.store.clearCalls)

            h.store.failClear = true
            h.persistence.clear()
            h.testScope.runCurrent()
            assertEquals(HistoryIssue.Clear, h.persistence.issue.value)

            h.store.failClear = false
            h.persistence.retryClear()
            h.testScope.runCurrent()
            assertEquals(2, h.store.clearCalls)
            assertNull(h.persistence.issue.value)
        } finally {
            h.dispose()
        }
    }

    @Test(timeout = 10_000)
    fun `awaitRoomLoad returns without activation and waits through replaced activation jobs`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val h = harness(connected = false, activationGate = { gate.await() })
        try {
            h.persistence.switchRoom("room-a")
            h.persistence.awaitRoomLoad("room-a", h.persistence.generation)
            assertEquals(0, h.store.openCalls)

            h.persistence.activateRoom()
            h.persistence.activateRoom()
            val waiting = h.scope.async {
                started.complete(Unit)
                h.persistence.awaitRoomLoad("room-a", h.persistence.generation)
            }
            h.testScope.runCurrent()
            assertTrue(started.isCompleted)
            assertFalse(waiting.isCompleted)
            gate.complete(Unit)
            h.testScope.runCurrent()
            assertTrue(waiting.isCompleted)
            waiting.await()
            assertTrue(h.store.openCalls >= 1)
        } finally {
            h.dispose()
        }
    }

    // ---------- unread bookkeeping and store error wrappers ----------

    @Test
    fun `pendingUnreadCount guards missing paging stale generation migration and unreadable overlay`() = runTest {
        val noStore = harness(store = CoverageStore())
        try {
            assertNull(noStore.persistence.pendingUnreadCount("room-a", 0))
        } finally {
            noStore.dispose()
        }

        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.activate()
            assertNull(snapshot.persistence.pendingUnreadCount("room-a", snapshot.persistence.generation))
        } finally {
            snapshot.dispose()
        }

        val h = harness()
        try {
            h.activate()
            val generation = h.persistence.generation
            assertNull(h.persistence.pendingUnreadCount("room-a", generation - 1))
            assertNull(h.persistence.pendingUnreadCount("room-b", generation))
            h.store.pendingReadable = false
            assertNull(h.persistence.pendingUnreadCount("room-a", generation))
            h.store.pendingReadable = true
            h.store.openOutcomeOverride = HistoryLoad.Error
            assertNull(h.persistence.pendingUnreadCount("room-a", generation))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `pendingUnreadCount computes exact metadata and falls back to paging older pages`() = runTest {
        val h = harness()
        try {
            h.activate()
            h.store.seed(
                "room-a",
                msg("s1"),
                msg("s2", status = MessageStatus.Read),
                msg("s3", imagePending = true),
            )
            h.store.hasOlder = true
            h.store.oldestCursor = 1_000L
            h.store.unreadCountOverride = 2
            h.store.unreadIncompleteOverride = 1
            h.store.pending = PendingChanges(
                messages = listOf(msg("p1"), msg("s1", status = MessageStatus.Read)),
                deletedIds = setOf("s3"),
                markAllRead = true,
                readIds = setOf("s1"),
            )
            assertEquals(1, h.persistence.pendingUnreadCount("room-a", h.persistence.generation))

            h.store.unreadIncompleteOverride = null
            h.store.olderOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(
                    msg("old-incomplete", sentAtMillis = 500L, imagePending = true),
                    msg("old-incomplete", sentAtMillis = 500L, imagePending = true),
                    msg("old-complete", sentAtMillis = 600L),
                ),
                oldestCursor = 500L,
            )
            val olderCalls = h.store.loadOlderCalls
            assertEquals(2, h.persistence.pendingUnreadCount("room-a", h.persistence.generation))
            assertTrue(h.store.loadOlderCalls > olderCalls)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `pendingUnreadCount handles empty page and precise pending reads`() = runTest {
        val h = harness()
        try {
            h.activate()
            h.store.openOutcomeOverride = HistoryLoad.Empty
            h.store.pending = PendingChanges(
                messages = listOf(msg("p1"), msg("p2", status = MessageStatus.Read)),
                deletedIds = setOf("gone"),
            )
            assertEquals(1, h.persistence.pendingUnreadCount("room-a", h.persistence.generation))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `unreadCountPaged guards non-paged stale generation and delegates to store`() = runTest {
        val snapshot = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            snapshot.activate()
            assertNull(snapshot.persistence.unreadCountPaged("room-a", snapshot.persistence.generation))
        } finally {
            snapshot.dispose()
        }

        val h = harness()
        try {
            h.activate()
            val generation = h.persistence.generation
            assertNull(h.persistence.unreadCountPaged("room-a", generation - 1))
            assertNull(h.persistence.unreadCountPaged("room-b", generation))
            h.store.unreadCountOverride = 7
            assertEquals(7, h.persistence.unreadCountPaged("room-a", generation))
            h.store.unreadCountOverride = null
            assertNull(h.persistence.unreadCountPaged("room-a", generation))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `read save and clearStore wrappers convert failures and propagate cancellation`() = runTest {
        val h = harness()
        try {
            val store = h.store
            assertEquals(HistoryLoad.Empty, h.persistence.read(store, "room-a"))
            store.loadOutcomeOverride = HistoryLoad.Error
            assertEquals(HistoryLoad.Error, h.persistence.read(store, "room-a"))
            store.loadOutcomeOverride = null
            store.failLoad = true
            assertEquals(HistoryLoad.Error, h.persistence.read(store, "room-a"))
            store.failLoad = false
            store.loadOutcomeOverride = HistoryLoad.Unsupported(9)
            assertEquals(HistoryLoad.Unsupported(9), h.persistence.read(store, "room-a"))
            store.loadOutcomeOverride = null

            assertTrue(h.persistence.save(store, "room-a", listOf(msg("m1"))))
            store.failSave = true
            assertFalse(h.persistence.save(store, "room-a", listOf(msg("m2"))))
            store.failSave = false

            assertTrue(h.persistence.clearStore(store))
            store.failClear = true
            assertFalse(h.persistence.clearStore(store))
            store.failClear = false

            val cancellationStore = object : CoverageStore() {
                override fun loadOutcome(roomId: String): HistoryLoad = throw CancellationException("cancelled read")
                override fun save(roomId: String, messages: List<ChatMessage>): Boolean = throw CancellationException("cancelled save")
                override fun clear(): Boolean = throw CancellationException("cancelled clear")
            }
            assertTrue(runCatching { h.persistence.read(cancellationStore, "room-a") }.exceptionOrNull() is CancellationException)
            assertTrue(
                runCatching { h.persistence.save(cancellationStore, "room-a", emptyList()) }
                    .exceptionOrNull() is CancellationException,
            )
            assertTrue(runCatching { h.persistence.clearStore(cancellationStore) }.exceptionOrNull() is CancellationException)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `settlePagedPending storage write does not hold the repository state lock`() = runTest {
        val h = harness()
        try {
            h.store.pending = PendingChanges(messages = listOf(msg("p1")))
            h.store.failUpsert = true
            h.activate()
            assertTrue(h.persistence.isPendingMode())
            h.store.failUpsert = false

            val stateLockFree = CompletableDeferred<Unit>()
            var freeDuringWrite = false
            h.store.onBeforeUpsert = {
                try {
                    val probe = Thread {
                        kotlinx.coroutines.runBlocking {
                            h.host.withStateLock { stateLockFree.complete(Unit) }
                        }
                    }
                    probe.isDaemon = true
                    probe.start()
                    freeDuringWrite = runCatching {
                        kotlinx.coroutines.runBlocking {
                            kotlinx.coroutines.withTimeout(1_000L) { stateLockFree.await() }
                        }
                    }.isSuccess
                    probe.join(1_000L)
                } finally {
                    h.store.onBeforeUpsert = null
                }
            }

            h.persistence.flushNow()
            h.testScope.runCurrent()

            assertTrue("state lock must stay free while settle writes to storage", freeDuringWrite)
            assertFalse(h.persistence.isPendingMode())
            assertNotNull(h.store.findById("room-a", "p1"))
            assertEquals(listOf("p1"), h.host.pagedLoaded?.map { it.id })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `settlePagedPending skips stale publication when revision changes during storage write`() = runTest {
        val h = harness()
        try {
            h.store.pending = PendingChanges(messages = listOf(msg("p1")))
            h.store.failUpsert = true
            h.activate()
            assertTrue(h.persistence.isPendingMode())
            h.store.failUpsert = false

            h.store.onBeforeUpsert = {
                try {
                    h.host.revisionValue += 1
                } finally {
                    h.store.onBeforeUpsert = null
                }
            }
            h.host.pagedLoaded = null
            h.persistence.flushNow()
            h.testScope.runCurrent()

            assertNull("stale settled page must not overwrite a newer commit", h.host.pagedLoaded)
            assertTrue(h.host.revisionChanges > 0)
            assertFalse(h.persistence.isPendingMode())
            assertNotNull(h.store.findById("room-a", "p1"))
        } finally {
            h.dispose()
        }
    }
}
