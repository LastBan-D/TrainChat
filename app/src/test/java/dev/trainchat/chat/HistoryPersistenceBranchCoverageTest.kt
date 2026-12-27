package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Branch-focused coverage for [HistoryPersistence]: pending overlay merging,
 * paged activation/settlement, store wrappers, older pages and flush guards.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class HistoryPersistenceBranchCoverageTest {

    private fun msg(
        id: String,
        isMine: Boolean = false,
        isSystem: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        sentAtMillis: Long = 1_000L,
        senderId: String? = when {
            isMine -> "me"
            isSystem -> null
            else -> "peer"
        },
        imageBase64: String? = null,
        imagePending: Boolean = false,
        reactions: Map<String, Int> = emptyMap(),
        reactionKeys: List<String> = emptyList(),
        text: String = "message $id",
    ) = ChatMessage(
        id = id,
        text = text,
        sentAtMillis = sentAtMillis,
        isMine = isMine,
        isSystem = isSystem,
        status = status,
        senderId = senderId,
        imageBase64 = imageBase64,
        imagePending = imagePending,
        reactions = reactions,
        reactionKeys = reactionKeys,
    )

    private open class CoverageStore :
        PagedMessageStore,
        StoredUnreadMetadata {
        override var supportsPaging: Boolean = true
        val records = mutableMapOf<String, MutableList<ChatMessage>>()
        var pending: PendingChanges = PendingChanges()
        var pendingReadable: Boolean = true
        var pendingLoadLimit: Int? = null
        var pendingLoadCalls: Int = 0
        var cancelLoadPending: Boolean = false
        var cancelSavePending: Boolean = false
        var cancelClearPending: Boolean = false
        var failLoad: Boolean = false
        var failSave: Boolean = false
        var failClear: Boolean = false
        var failOpen: Boolean = false
        var failOlder: Boolean = false
        var cancelOlder: Boolean = false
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
        var openCalls: Int = 0
        var loadOlderCalls: Int = 0
        var saveCalls: Int = 0
        var clearCalls: Int = 0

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
            return true
        }

        override fun clear(): Boolean {
            clearCalls += 1
            if (failClear) throw IllegalStateException("clear failed")
            records.clear()
            pending = PendingChanges()
            return true
        }

        @Suppress("ThrowsCount")
        override fun loadPendingChanges(roomId: String): PendingChanges? {
            if (cancelLoadPending) throw CancellationException("cancelled pending load")
            pendingLoadCalls += 1
            val limit = pendingLoadLimit
            if (limit != null && pendingLoadCalls > limit) throw IllegalStateException("pending load limit")
            if (!pendingReadable) throw IllegalStateException("pending unreadable")
            return pending
        }

        override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
            if (cancelSavePending) throw CancellationException("cancelled pending save")
            if (failSavePending) throw IllegalStateException("pending save failed")
            pending = changes
            return true
        }

        override fun clearPending(roomId: String): Boolean {
            if (cancelClearPending) throw CancellationException("cancelled pending clear")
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
                unreadCount = unreadCountOverride ?: page.count {
                    !it.isMine && !it.isSystem && it.status != MessageStatus.Read
                },
            )
        }

        var relativeOutcome: HistoryLoad = HistoryLoad.Error

        override fun loadRelative(roomId: String, anchorId: String, limit: Int, newer: Boolean): HistoryLoad = relativeOutcome

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
            loadOlderCalls += 1
            if (cancelOlder) throw CancellationException("cancelled older load")
            if (failOlder) throw IllegalStateException("loadOlder failed")
            olderOutcomeOverride?.let { return it }
            val older = records[roomId].orEmpty().filter { it.sentAtMillis < beforeCursor }
            val page = older.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = page.firstOrNull()?.sentAtMillis,
                hasOlder = older.size > page.size,
                totalCount = totalCountOverride ?: records[roomId].orEmpty().size,
            )
        }

        override fun findById(roomId: String, id: String): ChatMessage? = records[roomId]?.firstOrNull { it.id == id }

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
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
                val readable = !message.isMine &&
                    !message.isSystem &&
                    message.status != MessageStatus.Read
                if (readable && !message.imagePending) {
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

        override suspend fun <T> withStateLock(block: suspend () -> T): T = block()

        override fun onHistoryRevisionChanged() {
            revisionChanges += 1
        }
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

    @Test
    fun `persistPending merges precise read boundaries and rejects tombstoned upserts`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            val a = msg("a")
            val b = msg("b")
            val c = msg("c")

            assertTrue(
                h.persistence.persistPending(
                    "room-a",
                    generation,
                    emptyList(),
                    markAllRead = true,
                    upserts = listOf(a, b),
                ),
            )
            assertTrue(h.store.pending.markAllRead)
            assertNull(h.store.pending.readIds)

            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), markReadIds = setOf("a")))
            assertEquals(setOf("a", "b"), h.store.pending.readIds)

            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), markReadIds = setOf("c")))
            assertEquals(setOf("a", "b", "c"), h.store.pending.readIds)

            assertTrue(
                h.persistence.persistPending("room-a", generation, emptyList(), deletes = setOf("a")),
            )
            assertTrue("a" in h.store.pending.deletedIds)
            assertFalse(
                "tombstoned ids cannot be revived by an upsert",
                h.persistence.persistPending("room-a", generation, emptyList(), upserts = listOf(a)),
            )
            assertTrue(
                h.persistence.persistPending("room-a", generation, emptyList(), upserts = listOf(c)),
            )
            assertTrue("a" !in h.store.pending.messages.map { it.id })
            assertTrue("c" in h.store.pending.messages.map { it.id })

            h.store.pending = PendingChanges()
            assertTrue(h.persistence.persistPending("room-a", generation, emptyList(), markReadIds = setOf("x")))
            assertEquals(setOf("x"), h.store.pending.readIds)
            assertFalse(h.store.pending.markAllRead)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `mergeOverBase preserves photos reaction merge and incomplete read normalization`() = runTest {
        val h = harness()
        try {
            val merged = h.persistence.mergeOverBase(
                msg(
                    "m",
                    imageBase64 = "AAAA",
                    reactions = mapOf("👍" to 2),
                    reactionKeys = listOf("base"),
                ),
                msg(
                    "m",
                    imageBase64 = "BBBB",
                    reactions = mapOf("👍" to 3, "🎉" to 1),
                    reactionKeys = listOf("incoming"),
                ),
            )
            assertEquals("BBBB", merged.imageBase64)
            assertEquals(mapOf("👍" to 3, "🎉" to 1), merged.reactions)
            assertEquals(listOf("base", "incoming"), merged.reactionKeys)

            val copiedPhoto = h.persistence.mergeOverBase(msg("photo", imageBase64 = "BASE"), msg("photo"))
            assertEquals("BASE", copiedPhoto.imageBase64)
            assertFalse(copiedPhoto.imagePending)

            val keyOnly = h.persistence.mergeOverBase(
                msg("keys", reactionKeys = listOf("k1")),
                msg("keys", reactionKeys = listOf("k2")),
            )
            assertEquals(listOf("k1", "k2"), keyOnly.reactionKeys)
            assertTrue(keyOnly.reactions.isEmpty())

            val incomingOnly = h.persistence.mergeOverBase(
                msg("plain"),
                msg("plain", reactions = mapOf("🔥" to 1), reactionKeys = listOf("ik")),
            )
            assertEquals(mapOf("🔥" to 1), incomingOnly.reactions)
            assertEquals(listOf("ik"), incomingOnly.reactionKeys)

            val ownPhoto = h.persistence.mergeOverBase(
                msg("own", isMine = true, imageBase64 = "MINE"),
                msg("own", isMine = true),
            )
            assertNull(ownPhoto.imageBase64)

            val systemPhoto = h.persistence.mergeOverBase(
                msg("sys", isSystem = true, imageBase64 = "SYS"),
                msg("sys", isSystem = true),
            )
            assertNull(systemPhoto.imageBase64)

            val normalized = h.persistence.mergeOverBase(
                msg("inc"),
                msg("inc", status = MessageStatus.Read, imagePending = true),
            )
            assertEquals(MessageStatus.Delivered, normalized.status)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `snapshot activation merges tombstones reads and non-incoming pending records`() = runTest {
        val store = CoverageStore().apply {
            supportsPaging = false
            loadOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(
                    msg("s1"),
                    msg("mine", isMine = true),
                    msg("sys", isSystem = true),
                    msg("incomplete", imagePending = true),
                    msg("read", status = MessageStatus.Read),
                ),
            )
            pending = PendingChanges(
                messages = listOf(
                    msg("pmine", isMine = true),
                    msg("psys", isSystem = true),
                    msg("pincomplete", imagePending = true),
                    msg("pnew"),
                    msg("s1"),
                ),
                deletedIds = setOf("read"),
                markAllRead = true,
            )
        }
        val h = harness(store = store)
        try {
            h.activate()
            val visible = h.host.historyLoaded.orEmpty().associateBy { it.id }
            assertEquals(MessageStatus.Read, visible["s1"]?.status)
            assertEquals(MessageStatus.Delivered, visible["mine"]?.status)
            assertEquals(MessageStatus.Delivered, visible["sys"]?.status)
            assertEquals(MessageStatus.Delivered, visible["incomplete"]?.status)
            assertEquals(MessageStatus.Delivered, visible["pmine"]?.status)
            assertEquals(MessageStatus.Delivered, visible["psys"]?.status)
            assertEquals(MessageStatus.Delivered, visible["pincomplete"]?.status)
            assertEquals(MessageStatus.Read, visible["pnew"]?.status)
            assertNull(visible["read"])
            assertEquals(PendingChanges(), store.pending)
            assertNull(h.persistence.issue.value)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `snapshot activation applies precise pending read ids`() = runTest {
        val store = CoverageStore().apply {
            supportsPaging = false
            loadOutcomeOverride = HistoryLoad.Loaded(messages = listOf(msg("s1"), msg("s2")))
            pending = PendingChanges(messages = listOf(msg("s1"), msg("s2")), readIds = setOf("s1"))
        }
        val h = harness(store = store)
        try {
            h.activate()
            val visible = h.host.historyLoaded.orEmpty().associateBy { it.id }
            assertEquals(MessageStatus.Read, visible["s1"]?.status)
            assertEquals(MessageStatus.Delivered, visible["s2"]?.status)
            assertEquals(PendingChanges(), store.pending)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `paged activation settles delete mark-all and read-only pending overlays`() = runTest {
        val deleted = harness(
            store = CoverageStore().apply {
                seed("room-a", msg("s1"))
                pending = PendingChanges(
                    messages = listOf(msg("s1", text = "tombstone edit")),
                    deletedIds = setOf("s1"),
                )
            },
        )
        try {
            deleted.activate()
            assertTrue(deleted.host.pagedLoaded.orEmpty().isEmpty())
            assertEquals(0, deleted.host.lastPagedTotal)
            assertNull(deleted.store.findById("room-a", "s1"))
            assertEquals(PendingChanges(), deleted.store.pending)
            assertNull(deleted.persistence.issue.value)
        } finally {
            deleted.dispose()
        }

        val markAll = harness(
            store = CoverageStore().apply {
                seed("room-a", msg("s1"))
                pending = PendingChanges(markAllRead = true)
            },
        )
        try {
            markAll.activate()
            assertEquals(listOf("s1"), markAll.host.pagedLoaded?.map { it.id })
            assertEquals(MessageStatus.Read, markAll.store.findById("room-a", "s1")?.status)
            assertEquals(PendingChanges(), markAll.store.pending)
            assertNull(markAll.persistence.issue.value)
        } finally {
            markAll.dispose()
        }

        val readOnly = harness(
            store = CoverageStore().apply {
                seed("room-a", msg("s1"))
                pending = PendingChanges(readIds = setOf("s1"))
            },
        )
        try {
            readOnly.activate()
            assertEquals(listOf("s1"), readOnly.host.pagedLoaded?.map { it.id })
            assertEquals(PendingChanges(), readOnly.store.pending)
            assertNull(readOnly.persistence.issue.value)
        } finally {
            readOnly.dispose()
        }

        val emptyReadIds = harness(
            store = CoverageStore().apply {
                seed("room-a", msg("s1"))
                pending = PendingChanges(readIds = emptySet())
            },
        )
        try {
            emptyReadIds.activate()
            assertEquals(listOf("s1"), emptyReadIds.host.pagedLoaded?.map { it.id })
            assertEquals(PendingChanges(readIds = emptySet()), emptyReadIds.store.pending)
            assertNull(emptyReadIds.persistence.issue.value)
        } finally {
            emptyReadIds.dispose()
        }
    }

    @Test
    fun `stored outside page pending record is not appended but flushed to store`() = runTest {
        val store = CoverageStore().apply {
            val seeded = (0 until 60).map { msg("m$it", sentAtMillis = 1_000L + it) }.toTypedArray()
            seed("room-a", *seeded)
            pending = PendingChanges(
                messages = listOf(msg("m0", text = "edited old")),
            )
        }
        val h = harness(store = store)
        try {
            h.activate()
            assertEquals((10 until 60).map { "m$it" }, h.host.pagedLoaded.orEmpty().map { it.id })
            assertEquals(60, h.host.lastPagedTotal)
            assertEquals("edited old", store.findById("room-a", "m0")?.text)
            assertEquals(PendingChanges(), store.pending)
            assertNull(h.persistence.issue.value)
            assertTrue(h.host.revisionChanges > 0)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `loadOlderPage counts stored tombstones and pending outside records`() = runTest {
        val store = CoverageStore().apply {
            val seeded = (0 until 60).map { msg("m$it", sentAtMillis = 1_000L + it) }.toTypedArray()
            seed("room-a", *seeded)
            openOutcomeOverride = HistoryLoad.Error
        }
        val h = harness(store = store)
        try {
            h.activate()
            val generation = h.persistence.generation
            store.pending = PendingChanges(
                messages = listOf(
                    msg("m0", status = MessageStatus.Read),
                    msg("m8", status = MessageStatus.Read),
                    msg("ghost"),
                ),
                deletedIds = setOf("m6", "m0", "unknown"),
            )

            val older = h.persistence.loadOlderPage("room-a", generation, beforeCursor = 1_010L, limit = 5)
                as HistoryLoad.Loaded
            assertEquals(listOf("m5", "m7", "m8", "m9"), older.messages.map { it.id })
            assertEquals(MessageStatus.Read, older.messages.first { it.id == "m8" }.status)
            assertEquals(59, older.totalCount)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `cancellation from pending store operations propagates`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation

            h.store.cancelSavePending = true
            val saveError = runCatching {
                h.persistence.persistPending("room-a", generation, listOf(msg("m1")))
            }.exceptionOrNull()
            assertTrue(saveError is CancellationException)
            h.store.cancelSavePending = false

            h.store.cancelLoadPending = true
            val loadError = runCatching {
                h.persistence.persistPending("room-a", generation, listOf(msg("m2")))
            }.exceptionOrNull()
            assertTrue(loadError is CancellationException)
            h.store.cancelLoadPending = false
        } finally {
            h.dispose()
        }

        val snapshotStore = CoverageStore().apply {
            supportsPaging = false
            pending = PendingChanges(messages = listOf(msg("p1")))
            failSave = true
        }
        val snapshot = harness(store = snapshotStore)
        try {
            snapshot.activate()
            assertEquals(HistoryIssue.Save, snapshot.persistence.issue.value)
            snapshotStore.failSave = false
            snapshotStore.cancelClearPending = true
            val clearError = runCatching { snapshot.persistence.flushNow() }.exceptionOrNull()
            assertTrue(clearError is CancellationException)
            assertEquals(listOf("p1"), snapshotStore.stored("room-a").map { it.id })
            assertEquals(listOf("p1"), snapshotStore.pending.messages.map { it.id })
        } finally {
            snapshot.dispose()
        }
    }

    @Test
    fun `isReady and history activity guards cover missing room expected binding and clear`() = runTest {
        val plain = harness()
        try {
            assertTrue(plain.persistence.isReady(null))
            assertTrue(plain.persistence.isReady("room-a"))
        } finally {
            plain.dispose()
        }

        val bound = harness(expectedRoom = { "room-a" })
        try {
            assertFalse("missing room with expected binding is blocked", bound.persistence.isReady(null))
            assertTrue(bound.persistence.isReady("room-a"))
            assertFalse(bound.persistence.isReady("room-b"))
        } finally {
            bound.dispose()
        }

        val blocked = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            blocked.activate()
            blocked.messages.value = listOf(msg("m1"))
            blocked.store.failSave = true
            blocked.persistence.switchRoom("room-b")
            assertEquals(HistoryIssue.Switch, blocked.persistence.issue.value)
            assertFalse(blocked.persistence.isReady("room-a"))
            assertFalse(blocked.persistence.isReady(null))
        } finally {
            blocked.dispose()
        }

        val disconnected = harness(
            store = CoverageStore().apply { supportsPaging = false },
            connected = false,
        )
        try {
            disconnected.persistence.switchRoom("room-a")
            disconnected.persistence.clear()
            disconnected.messages.value = listOf(msg("m1"))
            disconnected.persistence.requestFlush()
            disconnected.persistence.flushNow()
            disconnected.testScope.runCurrent()
            assertEquals(0, disconnected.store.saveCalls)
            assertEquals(0, disconnected.store.openCalls)
            assertTrue(disconnected.store.stored("room-a").isEmpty())
        } finally {
            disconnected.dispose()
        }

        val failed = harness(store = CoverageStore().apply { supportsPaging = false })
        try {
            failed.store.failActivation()
            failed.activate()
            failed.messages.value = listOf(msg("m1"))
            failed.persistence.flushNow()
            assertEquals(0, failed.store.saveCalls)
            assertEquals("m1", failed.messages.value.single().id)
        } finally {
            failed.dispose()
        }
    }

    @Test
    fun `flushNow reports save and clear-pending failures then recovers`() = runTest {
        val store = CoverageStore().apply {
            supportsPaging = false
            pending = PendingChanges(messages = listOf(msg("p1")))
            failSave = true
        }
        val h = harness(store = store)
        try {
            h.activate()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            h.messages.value = listOf(msg("m1"))

            h.persistence.flushNow()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(store.stored("room-a").isEmpty())
            assertEquals(listOf("p1"), store.pending.messages.map { it.id })

            store.failSave = false
            store.failClearPending = true
            h.persistence.flushNow()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertEquals(listOf("m1"), store.stored("room-a").map { it.id })
            assertEquals(listOf("p1"), store.pending.messages.map { it.id })

            store.failClearPending = false
            h.persistence.flushNow()
            assertNull(h.persistence.issue.value)
            assertEquals(PendingChanges(), store.pending)
            assertEquals(listOf("m1"), store.stored("room-a").map { it.id })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `persistSnapshot requestFlush clears and reports save issue`() = runTest {
        val store = CoverageStore().apply { supportsPaging = false }
        val h = harness(store = store)
        try {
            h.activate()
            h.messages.value = listOf(msg("m1"))
            store.failSave = true
            h.persistence.requestFlush()
            h.testScope.runCurrent()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(store.stored("room-a").isEmpty())

            store.failSave = false
            h.persistence.requestFlush()
            h.testScope.runCurrent()
            assertNull(h.persistence.issue.value)
            assertEquals(listOf("m1"), store.stored("room-a").map { it.id })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `paged activation retries after read failure and clears read issue`() = runTest {
        val h = harness()
        try {
            h.store.seed("room-a", msg("s1"))
            h.store.failActivation()
            h.activate()
            assertEquals(HistoryIssue.Read, h.persistence.issue.value)
            assertTrue(h.persistence.isPendingMode())

            h.store.loadOutcomeOverride = null
            h.store.openOutcomeOverride = null
            h.persistence.activateRoom()
            h.testScope.runCurrent()

            assertNull(h.persistence.issue.value)
            assertEquals(listOf("s1"), h.host.pagedLoaded?.map { it.id })
            assertEquals(listOf("room-a"), h.host.loadErrors)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `paged migration with empty pending overlay settles and clears save issue`() = runTest {
        val h = harness()
        try {
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("legacy")),
                migrationPending = true,
            )
            h.activate()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertEquals(listOf("legacy"), h.host.pagedLoaded?.map { it.id })
            assertFalse(h.persistence.isPendingMode())

            h.store.openOutcomeOverride = HistoryLoad.Loaded(messages = listOf(msg("migrated")))
            h.persistence.flushNow()
            h.testScope.runCurrent()

            assertNull(h.persistence.issue.value)
            assertEquals(listOf("migrated"), h.host.pagedLoaded?.map { it.id })
            assertEquals(PendingChanges(), h.store.pending)
            assertTrue(h.host.revisionChanges > 0)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `migration settle treats unreadable fresh pending as save failure then recovers`() = runTest {
        val store = CoverageStore().apply {
            pendingLoadLimit = 1
            openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("legacy")),
                migrationPending = true,
            )
        }
        val h = harness(store = store)
        try {
            h.activate()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(h.persistence.isPendingMode())
            assertEquals(listOf("legacy"), h.host.pagedLoaded?.map { it.id })

            store.pendingLoadLimit = null
            store.openOutcomeOverride = HistoryLoad.Loaded(messages = listOf(msg("migrated")))
            h.persistence.flushNow()
            h.testScope.runCurrent()

            assertNull(h.persistence.issue.value)
            assertFalse(h.persistence.isPendingMode())
            assertEquals(listOf("migrated"), h.host.pagedLoaded?.map { it.id })
            assertEquals(PendingChanges(), store.pending)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `normal paged settle treats unreadable fresh pending as save issue`() = runTest {
        val store = CoverageStore().apply {
            seed("room-a", msg("s1"))
            pendingLoadLimit = 1
        }
        val h = harness(store = store)
        try {
            h.activate()
            assertEquals(HistoryIssue.Save, h.persistence.issue.value)
            assertTrue(h.persistence.isPendingMode())
            assertEquals(listOf("s1"), h.host.pagedLoaded?.map { it.id })
            assertEquals(PendingChanges(), store.pending)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `storedIncomplete unread fallback handles older errors cancellation and repeated cursor`() = runTest {
        val h = harness()
        try {
            h.activate()
            h.store.pending = PendingChanges(markAllRead = true)
            h.store.unreadIncompleteOverride = null
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("cur-incomplete", imagePending = true)),
                oldestCursor = 1_000L,
                hasOlder = true,
                totalCount = 4,
                unreadCount = 2,
            )
            val generation = h.persistence.generation

            h.store.olderOutcomeOverride = HistoryLoad.Error
            assertEquals(1, h.persistence.pendingUnreadCount("room-a", generation))

            h.store.olderOutcomeOverride = null
            h.store.failOlder = true
            assertEquals(1, h.persistence.pendingUnreadCount("room-a", generation))
            h.store.failOlder = false

            h.store.cancelOlder = true
            val cancelled = runCatching {
                h.persistence.pendingUnreadCount("room-a", generation)
            }.exceptionOrNull()
            assertTrue(cancelled is CancellationException)
            h.store.cancelOlder = false

            h.store.olderOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(msg("old", sentAtMillis = 900L, imagePending = true)),
                oldestCursor = 1_000L,
                hasOlder = true,
                totalCount = 4,
            )
            assertEquals(2, h.persistence.pendingUnreadCount("room-a", generation))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `merged unread count accounts pending reads tombstones and clamps at zero`() = runTest {
        val h = harness()
        try {
            h.activate()
            h.store.openOutcomeOverride = HistoryLoad.Loaded(
                messages = listOf(
                    msg("base"),
                    msg("gone"),
                    msg("keep", status = MessageStatus.Read),
                ),
                oldestCursor = 1_000L,
                totalCount = 3,
                unreadCount = 0,
            )
            h.store.pending = PendingChanges(
                messages = listOf(
                    msg("base", status = MessageStatus.Read),
                    msg("new"),
                ),
                deletedIds = setOf("gone"),
            )
            assertEquals(0, h.persistence.pendingUnreadCount("room-a", h.persistence.generation))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `mergeAuthoritative upserts preserve incoming photo and read state selectively`() = runTest {
        val h = harness()
        try {
            h.store.failActivation()
            h.activate()
            val generation = h.persistence.generation
            h.store.seed("room-a", msg("mine-photo", isMine = true, imageBase64 = "MINE"))
            h.store.seed("room-a", msg("peer-photo", imageBase64 = "PEER", status = MessageStatus.Read))
            h.store.seed("room-a", msg("peer-photo-new", imageBase64 = "OLD", status = MessageStatus.Read))

            assertTrue(
                h.persistence.persistPending(
                    "room-a",
                    generation,
                    emptyList(),
                    upserts = listOf(
                        msg("mine-photo", isMine = true),
                        msg("peer-photo"),
                        msg("peer-photo-new", imageBase64 = "NEW"),
                    ),
                ),
            )
            val byId = h.store.pending.messages.associateBy { it.id }
            assertNull(byId["mine-photo"]?.imageBase64)
            assertEquals("PEER", byId["peer-photo"]?.imageBase64)
            assertEquals(MessageStatus.Read, byId["peer-photo"]?.status)
            assertFalse(byId["peer-photo"]?.imagePending == true)
            assertEquals("NEW", byId["peer-photo-new"]?.imageBase64)
            assertEquals(MessageStatus.Read, byId["peer-photo-new"]?.status)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `pending pages skip deletions and stored edits in both directions`() = runTest {
        val store = CoverageStore().apply {
            seed("room-a", msg("stored"))
            openOutcomeOverride = HistoryLoad.Error
        }
        val h = harness(store = store)
        try {
            h.activate()
            val generation = h.persistence.generation
            store.openOutcomeOverride = null
            store.pending = PendingChanges(
                messages = listOf("a", "b", "c", "deleted", "stored", "d", "e").map { msg(it) },
                deletedIds = setOf("deleted"),
                readIds = setOf("b", "d"),
            )
            suspend fun newer(id: String, limit: Int) = h.persistence.loadNewerPage("room-a", generation, id, limit)
            suspend fun older(id: String, limit: Int) = h.persistence.loadOlderPage("room-a", generation, null, limit, id)

            val forward = newer("c", 1) as HistoryLoad.Loaded
            assertEquals("d", forward.messages.single().id)
            assertEquals(MessageStatus.Read, forward.messages.single().status)
            assertTrue(forward.hasNewer)
            val last = newer("d", 3) as HistoryLoad.Loaded
            assertEquals("e", last.messages.single().id)
            assertFalse(last.hasNewer)
            assertEquals(HistoryLoad.Error, newer("unknown", 2))
            assertEquals(HistoryLoad.Error, newer("stored", 2))
            store.relativeOutcome = HistoryLoad.Empty
            assertEquals(HistoryLoad.Empty, newer("e", 2))
            val tail = newer("stored", 6) as HistoryLoad.Loaded
            assertEquals(listOf("a", "b", "c", "d", "e"), tail.messages.map { it.id })
            store.relativeOutcome = HistoryLoad.Loaded(listOf(msg("stored")))
            val mixed = newer("previous", 2) as HistoryLoad.Loaded
            assertEquals(listOf("stored", "a"), mixed.messages.map { it.id })
            assertTrue(mixed.hasNewer)
            store.relativeOutcome = HistoryLoad.Empty
            val backward = older("d", 2) as HistoryLoad.Loaded
            assertEquals(listOf("b", "c"), backward.messages.map { it.id })
            assertEquals(MessageStatus.Read, backward.messages.first().status)
            assertTrue(backward.hasOlder)
            val first = older("b", 3) as HistoryLoad.Loaded
            assertEquals(listOf("stored", "a"), first.messages.map { it.id })
            store.openOutcomeOverride = HistoryLoad.Error
            assertEquals(HistoryLoad.Error, older("a", 3))
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `awaitRoomLoad follows replacement load job and exits after clear`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var gateCalls = 0
        val h = harness(
            connected = false,
            activationGate = {
                gateCalls += 1
                if (gateCalls == 1) {
                    entered.complete(Unit)
                    release.await()
                }
            },
        )
        try {
            h.store.seed("room-a", msg("s1"))
            h.persistence.switchRoom("room-a")
            h.persistence.activateRoom()
            h.testScope.runCurrent()
            assertTrue(entered.isCompleted)

            val waiting = h.scope.async {
                h.persistence.awaitRoomLoad("room-a", h.persistence.generation)
            }
            h.testScope.runCurrent()
            assertFalse(waiting.isCompleted)

            h.persistence.activateRoom()
            h.testScope.runCurrent()
            assertTrue(waiting.isCompleted)
            assertEquals(listOf("s1"), h.host.pagedLoaded?.map { it.id })
        } finally {
            release.complete(Unit)
            h.dispose()
        }

        val clearEntered = CompletableDeferred<Unit>()
        val clearRelease = CompletableDeferred<Unit>()
        val clearing = harness(
            store = CoverageStore().apply { seed("room-a", msg("seed")) },
            connected = false,
            activationGate = {
                if (!clearEntered.isCompleted) {
                    clearEntered.complete(Unit)
                    clearRelease.await()
                }
            },
        )
        try {
            clearing.persistence.switchRoom("room-a")
            clearing.persistence.activateRoom()
            clearing.testScope.runCurrent()
            assertTrue(clearEntered.isCompleted)

            val waiting = clearing.scope.async {
                clearing.persistence.awaitRoomLoad("room-a", clearing.persistence.generation)
            }
            clearing.testScope.runCurrent()
            assertFalse(waiting.isCompleted)

            clearing.persistence.clear()
            clearing.testScope.runCurrent()
            assertTrue(waiting.isCompleted)
            assertNull(clearing.host.pagedLoaded)
            assertTrue(clearing.host.messages.value.isEmpty())
        } finally {
            clearRelease.complete(Unit)
            clearing.dispose()
        }
    }

    @Test
    fun inactiveRollbackChangesOnlyTheRequestedRecordAcrossStorageModes() = runTest {
        val h = harness()
        try {
            for (paging in listOf(true, false)) {
                val room = "inactive-$paging"
                h.store.supportsPaging = paging
                h.store.seed(room, msg("a"), msg("b"))
                h.persistence.rollbackInactive(room, "missing") { error("Missing record") }
                h.persistence.rollbackInactive(room, "a") { null }
                assertEquals(msg("a"), h.store.findById(room, "a"))
                h.persistence.rollbackInactive(room, "a") { it.copy(text = "restored") }
                assertEquals("restored", h.store.findById(room, "a")?.text)
                assertEquals(msg("b"), h.store.findById(room, "b"))
            }
        } finally {
            h.dispose()
        }
    }

    @Test
    fun inactiveRollbackRespectsPendingOverlayAndDeletion() = runTest {
        val h = harness()
        try {
            h.store.seed("room", msg("a"), msg("deleted"))
            h.store.pending = PendingChanges(
                messages = listOf(msg("b"), msg("a", text = "pending")),
                deletedIds = setOf("deleted"),
            )
            h.persistence.rollbackInactive("room", "deleted") { error("Deleted record") }
            h.persistence.rollbackInactive("room", "a") { null }
            h.persistence.rollbackInactive("room", "a") { it.copy(text = it.text + " restored") }
            assertEquals(listOf(msg("b"), msg("a", text = "pending restored")), h.store.pending.messages)
            assertEquals(setOf("deleted"), h.store.pending.deletedIds)
            assertEquals(msg("a"), h.store.findById("room", "a"))
            h.store.pendingReadable = false
            h.persistence.rollbackInactive("room", "a") { error("Unreadable overlay") }
        } finally {
            h.dispose()
        }
    }
}
