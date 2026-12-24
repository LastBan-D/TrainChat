package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.test.installMainDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Branch-focused coverage for inbound frames, read states, retries and rollbacks in [ChatRepository]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryBranchCoverageTest {

    private class TestTransport : RoomTransport {
        private val events = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 256)
        override val incomingEvents: Flow<RoomIncomingEvent> = events.asSharedFlow()
        override val incoming: Flow<Message> = incomingEvents.map { it.message }
        val sent = CopyOnWriteArrayList<Message>()
        var onSend: (suspend (Message) -> Unit)? = null

        override suspend fun send(message: Message) {
            sent += message
            onSend?.invoke(message)
        }

        suspend fun deliver(message: Message) {
            events.emit(RoomIncomingEvent(null, message))
        }
    }

    private class PagedMemoryStore : PagedMessageStore {
        val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
        var openOutcome: HistoryLoad? = null
        var openHasOlder: Boolean? = null
        var olderOutcome: HistoryLoad? = null
        var failWrites = false
        var failMarkAllRead = false
        var failMarkRead = false
        var failClear = false
        var failPending = false
        var failClearPending = false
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

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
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

        override fun markAllRead(roomId: String): Boolean {
            onMarkAllRead?.invoke()
            if (failMarkAllRead) return false
            records(roomId).replaceAll { message ->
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

    private class MemoryStore : MessageStore {
        val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
        var pending: PendingChanges? = null
        var failLoad = false
        var failSave = false
        var failPending = false

        override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

        override fun loadOutcome(roomId: String): HistoryLoad = if (failLoad) HistoryLoad.Error else super.loadOutcome(roomId)

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (failSave) return false
            rooms[roomId] = messages.toMutableList()
            return true
        }

        override fun clear(): Boolean = true

        override fun loadPendingChanges(roomId: String): PendingChanges = pending ?: PendingChanges()

        override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
            if (failPending) return false
            pending = changes
            return true
        }

        override fun clearPending(roomId: String): Boolean {
            pending = null
            return true
        }
    }

    private inner class Fixture(
        val testScope: TestScope,
        val transport: TestTransport = TestTransport(),
        val store: MessageStore? = null,
        val imageValidator: (String) -> Boolean = { true },
        val peerKey: String? = null,
        val olderPageGate: (suspend () -> Unit)? = null,
        val activationGate: (suspend () -> Unit)? = null,
        val expectedRoom: (() -> String?)? = null,
    ) {
        val dispatcher = testScope.installMainDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var idSeq = 0
        val repository = ChatRepository(
            transport = transport,
            scope = scope,
            clock = { 10_000L },
            newId = { "gen-${idSeq++}" },
            store = store,
            localId = "me",
            isConnected = { true },
            imageDispatcher = UnconfinedTestDispatcher(testScope.testScheduler),
            storageDispatcher = dispatcher,
            imageValidator = { imageValidator(it) },
            expectedRoom = expectedRoom,
            currentPeerKey = { peerKey },
            olderPageGate = { olderPageGate?.invoke() },
            activationGate = { activationGate?.invoke() },
        )

        suspend fun startRoom(room: String = "room-a") {
            repository.start()
            repository.switchRoom(room)
            testScope.runCurrent()
        }

        fun dispose() {
            scope.cancel()
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.fixture(
        transport: TestTransport = TestTransport(),
        store: MessageStore? = null,
        imageValidator: (String) -> Boolean = { true },
        peerKey: String? = null,
        olderPageGate: (suspend () -> Unit)? = null,
        activationGate: (suspend () -> Unit)? = null,
        expectedRoom: (() -> String?)? = null,
    ): Fixture = Fixture(
        this,
        transport,
        store,
        imageValidator,
        peerKey,
        olderPageGate,
        activationGate,
        expectedRoom,
    )

    private fun wire(
        id: String = "m1",
        text: String = "hello",
        senderId: String? = "peer",
        senderKey: String? = "peer-key",
        imageChunks: Int? = null,
    ) = ChatMessageWire(
        id = id,
        text = text,
        sentAtMillis = 10_000L,
        senderId = senderId,
        senderKey = senderKey,
        imageChunks = imageChunks,
    )

    private fun seed(
        id: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = if (isMine) "me" else "peer",
        senderKey: String? = if (isMine) "me-key" else "peer-key",
        sentAtMillis: Long = 1_000L,
        imageBase64: String? = null,
        imagePending: Boolean = false,
        recipientKey: String? = null,
        reactions: Map<String, Int> = emptyMap(),
        reactionKeys: List<String> = emptyList(),
    ) = ChatMessage(
        id = id,
        text = "seed $id",
        sentAtMillis = sentAtMillis,
        isMine = isMine,
        status = status,
        senderId = senderId,
        senderKey = senderKey,
        imageBase64 = imageBase64,
        imagePending = imagePending,
        recipientKey = recipientKey,
        reactions = reactions,
        reactionKeys = reactionKeys,
    )

    @Test
    fun `incoming edit reaction and delete frames update repository and storage`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertEquals(1, f.repository.unread.value)

            f.transport.deliver(ChatEdit(id = "m1", text = "edited", senderId = "peer", senderKey = "peer-key"))
            f.testScope.runCurrent()
            assertEquals("edited", f.repository.messages.value.single().text)
            assertEquals("edited", store.findById("room-a", "m1")?.text)

            f.transport.deliver(
                Reaction(
                    messageId = "m1",
                    emoji = "👍",
                    senderId = "peer",
                    senderName = "Peer",
                    senderKey = "peer-key",
                ),
            )
            f.testScope.runCurrent()
            assertEquals(mapOf("👍" to 1), f.repository.messages.value.single().reactions)
            assertTrue("peer|m1|👍" in f.repository.messages.value.single().reactionKeys)
            assertEquals(mapOf("👍" to 1), store.findById("room-a", "m1")?.reactions)

            f.transport.deliver(ChatDelete(id = "m1", senderId = "peer", senderKey = "peer-key"))
            f.testScope.runCurrent()
            assertTrue(f.repository.messages.value.isEmpty())
            assertNull(store.findById("room-a", "m1"))
            assertEquals(0, f.repository.unread.value)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `markRead in pending paged mode marks complete rows and uses overlay fallback count`() = runTest {
        val store = PagedMemoryStore().apply { openOutcome = HistoryLoad.Error }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(wire("complete"))
            f.transport.deliver(wire("incomplete", imageChunks = 2))
            f.testScope.runCurrent()
            assertEquals(2, f.repository.unread.value)
            assertEquals(1, f.repository.pendingImageCount())
            f.transport.sent.clear()

            f.repository.markRead()
            f.testScope.runCurrent()

            val byId = f.repository.messages.value.associateBy { it.id }
            assertEquals(MessageStatus.Read, byId["complete"]?.status)
            assertEquals(MessageStatus.Delivered, byId["incomplete"]?.status)
            assertEquals(1, f.repository.unread.value)
            assertEquals(listOf("complete"), f.transport.sent.filterIsInstance<ChatAck>().map { it.id })
            assertEquals(setOf("complete"), store.pending?.readIds)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `markRead pending failure leaves unread state and sends no ack`() = runTest {
        val store = MemoryStore().apply { failLoad = true }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(wire("m1"))
            f.testScope.runCurrent()
            assertEquals(1, f.repository.unread.value)
            store.failPending = true
            f.transport.sent.clear()

            f.repository.markRead()
            f.testScope.runCurrent()

            assertEquals(MessageStatus.Delivered, f.repository.messages.value.single().status)
            assertEquals(1, f.repository.unread.value)
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `operations before a room is selected are safe no-ops`() = runTest {
        val f = fixture(store = PagedMemoryStore())
        try {
            f.repository.markRead()
            f.repository.resendReadReceipts()
            f.repository.retryFailed()
            f.testScope.runCurrent()

            assertNull(f.repository.sendInRoom("room-a", "text"))
            assertFalse(f.repository.edit("missing", "text"))
            assertFalse(f.repository.delete("missing"))
            assertFalse(f.repository.react("missing", "👍"))
            assertFalse(f.repository.retry("missing"))
            assertFalse(f.repository.loadOlder())
            assertTrue(f.transport.sent.isEmpty())
            assertTrue(f.repository.messages.value.isEmpty())
            assertEquals(0, f.repository.unread.value)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `resendReadReceipts covers memory pending and distinct stored targets`() = runTest {
        val memoryOnly = fixture()
        try {
            memoryOnly.startRoom()
            memoryOnly.transport.deliver(wire("m1"))
            memoryOnly.testScope.runCurrent()
            memoryOnly.repository.markRead()
            memoryOnly.testScope.runCurrent()
            memoryOnly.transport.sent.clear()

            memoryOnly.repository.resendReadReceipts()
            memoryOnly.testScope.runCurrent()
            assertEquals(
                listOf("m1"),
                memoryOnly.transport.sent.filterIsInstance<ChatAck>().map { it.id },
            )
        } finally {
            memoryOnly.dispose()
        }

        val pendingStore = PagedMemoryStore().apply { openOutcome = HistoryLoad.Error }
        val pending = fixture(store = pendingStore)
        try {
            pending.startRoom()
            pending.transport.deliver(wire("m1"))
            pending.testScope.runCurrent()
            pending.repository.markRead()
            pending.testScope.runCurrent()
            pending.transport.sent.clear()

            pending.repository.resendReadReceipts()
            pending.testScope.runCurrent()
            assertEquals(
                listOf("m1"),
                pending.transport.sent.filterIsInstance<ChatAck>().map { it.id },
            )
        } finally {
            pending.dispose()
        }

        val storedStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("shared", status = MessageStatus.Read),
                seed("stored", status = MessageStatus.Delivered),
            )
            storedReadTargets = listOf("shared" to "peer", "stored" to "peer")
        }
        val stored = fixture(store = storedStore)
        try {
            stored.startRoom()
            stored.transport.sent.clear()
            stored.repository.resendReadReceipts()
            stored.testScope.runCurrent()
            assertEquals(
                listOf("shared", "stored"),
                stored.transport.sent.filterIsInstance<ChatAck>().map { it.id },
            )
        } finally {
            stored.dispose()
        }
    }

    @Test
    fun `markRead paged all-complete uses stored count and stale session skips publish`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.repository.markRead()
            f.testScope.runCurrent()

            assertEquals(MessageStatus.Read, store.findById("room-a", "m1")?.status)
            assertEquals(MessageStatus.Read, f.repository.messages.value.single().status)
            assertEquals(0, f.repository.unread.value)
            assertTrue(f.transport.sent.none { it is ChatAck })
        } finally {
            f.dispose()
        }

        val racingStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val racing = fixture(store = racingStore)
        try {
            racing.startRoom()
            racingStore.onMarkAllRead = { racing.repository.clear() }
            racing.repository.markRead()
            racing.testScope.runCurrent()

            assertTrue(racing.repository.messages.value.isEmpty())
            assertEquals(0, racing.repository.unread.value)
            assertTrue(racing.transport.sent.none { it is ChatAck })
            assertTrue(racingStore.rooms.isEmpty())
        } finally {
            racing.dispose()
        }
    }

    @Test
    fun `retry rejects second image validation failure and committing retry status failure`() = runTest {
        val photoStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("photo", isMine = true, status = MessageStatus.Failed, imageBase64 = "AAAA"),
            )
        }
        var validations = 0
        val photo = fixture(
            store = photoStore,
            imageValidator = {
                validations += 1
                validations == 1
            },
        )
        try {
            photo.startRoom()
            assertFalse(photo.repository.retry("photo"))
            assertTrue(photo.transport.sent.isEmpty())
            assertEquals(2, validations)
            assertEquals(MessageStatus.Failed, photoStore.findById("room-a", "photo")?.status)
        } finally {
            photo.dispose()
        }

        val blockedStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("failed", isMine = true, status = MessageStatus.Failed),
            )
        }
        val blocked = fixture(store = blockedStore, peerKey = "guest-key")
        try {
            blocked.startRoom()
            blockedStore.failWrites = true
            assertFalse(blocked.repository.retry("failed"))
            assertTrue(blocked.transport.sent.isEmpty())
            assertNull(blockedStore.findById("room-a", "failed")?.recipientKey)
            assertEquals(MessageStatus.Failed, blockedStore.findById("room-a", "failed")?.status)
        } finally {
            blocked.dispose()
        }
    }

    @Test
    fun `retry succeeds for sending status without recipient and after ack updates to read`() = runTest {
        val sendingStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("sending", isMine = true, status = MessageStatus.Sending),
                seed("legacy-failed", isMine = true, status = MessageStatus.Failed),
            )
        }
        val sending = fixture(store = sendingStore)
        try {
            sending.startRoom()
            assertTrue(sending.repository.retry("sending"))
            assertTrue(sending.repository.retry("legacy-failed"))
            assertEquals(MessageStatus.Sent, sendingStore.findById("room-a", "sending")?.status)
            assertEquals(MessageStatus.Sent, sendingStore.findById("room-a", "legacy-failed")?.status)
            assertNull(sendingStore.findById("room-a", "legacy-failed")?.recipientKey)
            assertEquals(
                listOf("sending", "legacy-failed"),
                sending.transport.sent.filterIsInstance<ChatMessageWire>().map { it.id },
            )
        } finally {
            sending.dispose()
        }

        val ackedStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true, status = MessageStatus.Sent))
        }
        val acked = fixture(store = ackedStore)
        try {
            acked.startRoom()
            acked.transport.onSend = { message ->
                if (message is ChatMessageWire && message.id == "m1") {
                    acked.transport.deliver(
                        ChatAck(id = "m1", read = true, senderId = "peer", senderKey = "peer-key", to = "me"),
                    )
                    acked.testScope.runCurrent()
                }
            }
            assertTrue(acked.repository.retry("m1"))
            assertEquals(MessageStatus.Read, ackedStore.findById("room-a", "m1")?.status)
        } finally {
            acked.dispose()
        }
    }

    @Test
    fun `send and sendImage failure paths preserve or fail status based on acknowledgements and storage`() = runTest {
        val readStore = PagedMemoryStore()
        val readAck = fixture(store = readStore)
        try {
            readAck.startRoom()
            readAck.transport.onSend = { message ->
                if (message is ChatMessageWire) {
                    readAck.transport.deliver(
                        ChatAck(id = message.id, read = true, senderId = "peer", senderKey = "peer-key", to = "me"),
                    )
                    readAck.testScope.runCurrent()
                    error("offline")
                }
            }
            val sent = readAck.repository.send("hello")!!
            assertNotNull(sent)
            assertEquals(MessageStatus.Failed, sent.status)
            assertEquals(MessageStatus.Read, readStore.findById("room-a", sent.id)?.status)
            assertEquals(MessageStatus.Read, readAck.repository.messages.value.single { it.id == sent.id }.status)
        } finally {
            readAck.dispose()
        }

        val completeStore = PagedMemoryStore()
        val complete = fixture(store = completeStore)
        try {
            complete.startRoom()
            complete.transport.onSend = { message ->
                if (message is ChatMessageWire) completeStore.failWrites = true
            }
            val sent = complete.repository.send("hello")!!
            assertEquals(MessageStatus.Failed, sent.status)
            assertEquals(MessageStatus.Sending, completeStore.findById("room-a", sent.id)?.status)
            assertEquals(MessageStatus.Sending, complete.repository.messages.value.single { it.id == sent.id }.status)
        } finally {
            complete.dispose()
        }

        val imageStore = PagedMemoryStore()
        val image = fixture(store = imageStore)
        try {
            image.startRoom()
            image.transport.onSend = { message ->
                if (message is ChatMessageWire) error("offline")
            }
            val sent = image.repository.sendImage("AAAA")!!
            assertEquals(MessageStatus.Failed, sent.status)
            assertEquals(MessageStatus.Failed, imageStore.findById("room-a", sent.id)?.status)
            assertTrue(image.transport.sent.filterIsInstance<ChatImageChunk>().isEmpty())
        } finally {
            image.dispose()
        }
    }

    @Test
    fun `delete commit failure and reaction rollbacks over stored and window records`() = runTest {
        val deleteStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val deleteFixture = fixture(store = deleteStore)
        try {
            deleteFixture.startRoom()
            deleteStore.failWrites = true
            assertFalse(deleteFixture.repository.delete("m1"))
            assertTrue(deleteFixture.repository.messages.value.any { it.id == "m1" })
            assertEquals(MessageStatus.Delivered, deleteStore.findById("room-a", "m1")?.status)
        } finally {
            deleteFixture.dispose()
        }

        val reactStore = PagedMemoryStore().apply {
            rooms["room-a"] = (0 until 60).map { index ->
                if (index == 1) {
                    seed(
                        "m1",
                        sentAtMillis = 1_001L,
                        reactions = mapOf("👍" to 1),
                        reactionKeys = listOf("peer|m1|👍"),
                    )
                } else {
                    seed("m$index", sentAtMillis = 1_000L + index)
                }
            }.toMutableList()
        }
        val reactFixture = fixture(store = reactStore)
        try {
            reactFixture.startRoom()
            assertFalse(reactFixture.repository.messages.value.any { it.id == "m1" })
            reactFixture.transport.onSend = { if (it is Reaction) error("send failed") }
            assertFalse(reactFixture.repository.react("m1", "👍"))
            assertEquals(mapOf("👍" to 1), reactStore.findById("room-a", "m1")?.reactions)
            assertEquals(listOf("peer|m1|👍"), reactStore.findById("room-a", "m1")?.reactionKeys)
        } finally {
            reactFixture.dispose()
        }

        val windowReaction = fixture()
        try {
            windowReaction.startRoom()
            val sent = windowReaction.repository.send("hi")!!
            windowReaction.transport.sent.clear()
            var nestedDelete = false
            windowReaction.transport.onSend = { message ->
                if (message is Reaction && !nestedDelete) {
                    nestedDelete = true
                    assertTrue(windowReaction.repository.delete(sent.id))
                    error("reaction failed")
                }
            }
            assertFalse(windowReaction.repository.react(sent.id, "👍"))
            assertTrue(windowReaction.repository.messages.value.isEmpty())
            assertEquals(0, windowReaction.repository.trackedReactionCount())
        } finally {
            windowReaction.dispose()
        }

        val rollbackStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val rollbackFixture = fixture(store = rollbackStore)
        try {
            rollbackFixture.startRoom()
            rollbackFixture.transport.onSend = { message ->
                if (message is Reaction) {
                    rollbackStore.failWrites = true
                    error("send failed")
                }
            }
            assertFalse(rollbackFixture.repository.react("m1", "👍"))
            assertEquals(mapOf("👍" to 1), rollbackStore.findById("room-a", "m1")?.reactions)
            assertEquals(mapOf("👍" to 1), rollbackFixture.repository.messages.value.single().reactions)
        } finally {
            rollbackFixture.dispose()
        }
    }

    @Test
    fun `retryFailed resends failed memory message and is a no-op when not ready`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.onSend = { if (it is ChatMessageWire) error("offline") }
            val failed = f.repository.send("first")!!
            assertNotNull(failed)
            assertEquals(MessageStatus.Failed, f.repository.messages.value.single().status)
            f.transport.sent.clear()
            f.transport.onSend = null

            f.repository.retryFailed()
            f.testScope.runCurrent()

            assertEquals(
                listOf(failed.id),
                f.transport.sent.filterIsInstance<ChatMessageWire>().map { it.id },
            )
            assertEquals(MessageStatus.Sent, f.repository.messages.value.single().status)
        } finally {
            f.dispose()
        }

        val blocked = fixture(expectedRoom = { "room-b" })
        try {
            blocked.repository.start()
            blocked.repository.switchRoom("room-a")
            blocked.testScope.runCurrent()
            blocked.repository.retryFailed()
            assertFalse(blocked.repository.retry("missing"))
            blocked.testScope.runCurrent()
            assertTrue(blocked.transport.sent.isEmpty())
        } finally {
            blocked.dispose()
        }
    }

    @Test
    fun `notifyTyping skips queued send when room becomes not ready`() = runTest {
        var expected = "room-a"
        val f = fixture(expectedRoom = { expected })
        try {
            f.startRoom()
            f.repository.notifyTyping()
            expected = "room-b"
            f.testScope.runCurrent()
            assertTrue(f.transport.sent.none { it is Typing })

            f.repository.notifyTyping()
            f.testScope.runCurrent()
            assertTrue(f.transport.sent.none { it is Typing })
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `clear cancels typing stop frame and retryClear repeats a failed clear`() = runTest {
        val typingFixture = fixture()
        try {
            typingFixture.startRoom()
            typingFixture.repository.notifyTyping()
            typingFixture.testScope.runCurrent()
            assertTrue(typingFixture.transport.sent.any { it is Typing })
            typingFixture.transport.sent.clear()

            typingFixture.repository.clear()
            typingFixture.testScope.runCurrent()
            typingFixture.testScope.testScheduler.advanceTimeBy(ChatRepository.TYPING_STOP_MS)
            typingFixture.testScope.runCurrent()
            assertTrue(typingFixture.transport.sent.isEmpty())
        } finally {
            typingFixture.dispose()
        }

        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val clearFixture = fixture(store = store)
        try {
            clearFixture.startRoom()
            store.failClear = true
            clearFixture.repository.clear()
            clearFixture.testScope.runCurrent()
            assertEquals(HistoryIssue.Clear, clearFixture.repository.historyIssue.value)
            assertEquals(1, store.clearCalls)

            store.failClear = false
            clearFixture.repository.retryClear()
            clearFixture.testScope.runCurrent()
            assertNull(clearFixture.repository.historyIssue.value)
            assertEquals(2, store.clearCalls)
            assertTrue(clearFixture.repository.messages.value.isEmpty())
        } finally {
            clearFixture.dispose()
        }
    }

    @Test
    fun `edit rollback handles concurrent edits deletion and stored records outside window`() = runTest {
        val concurrentFixture = fixture()
        try {
            concurrentFixture.startRoom()
            val sent = concurrentFixture.repository.send("before")!!
            var nestedEdit = false
            concurrentFixture.transport.onSend = { message ->
                if (message is ChatEdit && !nestedEdit) {
                    nestedEdit = true
                    assertTrue(concurrentFixture.repository.edit(sent.id, "concurrent"))
                    error("first edit failed")
                }
            }
            assertFalse(concurrentFixture.repository.edit(sent.id, "after"))
            assertEquals(
                "concurrent",
                concurrentFixture.repository.messages.value.single { it.id == sent.id }.text,
            )
        } finally {
            concurrentFixture.dispose()
        }

        val deletedFixture = fixture()
        try {
            deletedFixture.startRoom()
            val sent = deletedFixture.repository.send("before")!!
            var nestedDelete = false
            deletedFixture.transport.onSend = { message ->
                if (message is ChatEdit && !nestedDelete) {
                    nestedDelete = true
                    assertTrue(deletedFixture.repository.delete(sent.id))
                    error("edit failed after delete")
                }
            }
            assertFalse(deletedFixture.repository.edit(sent.id, "after"))
            assertTrue(deletedFixture.repository.messages.value.isEmpty())
        } finally {
            deletedFixture.dispose()
        }

        val store = PagedMemoryStore().apply {
            rooms["room-a"] = (0 until 60).map { index ->
                if (index == 1) {
                    seed("m1", isMine = true, sentAtMillis = 1_001L)
                } else {
                    seed("m$index", sentAtMillis = 1_000L + index)
                }
            }.toMutableList()
        }
        val storedFixture = fixture(store = store)
        try {
            storedFixture.startRoom()
            assertFalse(storedFixture.repository.messages.value.any { it.id == "m1" })
            storedFixture.transport.onSend = { if (it is ChatEdit) error("edit failed") }
            assertFalse(storedFixture.repository.edit("m1", "after"))
            assertEquals("seed m1", store.findById("room-a", "m1")?.text)
        } finally {
            storedFixture.dispose()
        }
    }

    @Test
    fun `pending tombstone hides stored record and failed initial commits send nothing`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
            openOutcome = HistoryLoad.Error
        }
        val tombstone = fixture(store = store)
        try {
            tombstone.startRoom()
            assertTrue(tombstone.repository.delete("m1"))
            assertEquals(setOf("m1"), store.pending?.deletedIds)
            assertFalse(tombstone.repository.edit("m1", "edited"))
            assertFalse(tombstone.repository.react("m1", "👍"))
            assertFalse(tombstone.repository.delete("m1"))
            assertTrue(tombstone.transport.sent.isEmpty())
        } finally {
            tombstone.dispose()
        }

        val failingStore = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("mine", isMine = true))
        }
        val failing = fixture(store = failingStore)
        try {
            failing.startRoom()
            failingStore.failWrites = true
            assertFalse(failing.repository.edit("mine", "edited"))
            assertEquals("seed mine", failingStore.findById("room-a", "mine")?.text)
            assertFalse(failing.repository.react("mine", "👍"))
            assertTrue(failingStore.findById("room-a", "mine")?.reactions.orEmpty().isEmpty())
            assertTrue(failing.transport.sent.isEmpty())
        } finally {
            failing.dispose()
        }
    }
}
