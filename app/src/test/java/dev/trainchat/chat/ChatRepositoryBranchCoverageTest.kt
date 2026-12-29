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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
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
        var failNextCollection = false
        var collectionCount = 0
        var activeCollectors = 0
        override val incomingEvents: Flow<RoomIncomingEvent> = flow {
            collectionCount += 1
            activeCollectors += 1
            try {
                if (failNextCollection) {
                    failNextCollection = false
                    throw IllegalStateException("injected incoming source failure")
                }
                events.collect { emit(it) }
            } finally {
                activeCollectors -= 1
            }
        }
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
    fun `failed lookup suppresses ack and unavailable retry ids report a read failure`() = runTest {
        val store = object : PagedMessageStore by PagedMemoryStore() {
            override fun lookup(roomId: String, id: String): Result<ChatMessage?> = Result.failure(IllegalStateException("read"))

            override fun findRetryableIdsPage(
                roomId: String,
                sinceMillis: Long,
                recipientKey: String?,
                after: MessageScanCursor?,
                limit: Int,
            ): MessageScanPage<String>? = null

            override fun findReadReceiptTargetsPage(
                roomId: String,
                after: MessageScanCursor?,
                limit: Int,
            ): MessageScanPage<Pair<String, String>>? = null
        }
        val f = fixture(store = store)
        val log = dev.trainchat.diag.DiagnosticsLog
        val error = "не удалось прочитать запись или очередь отправки"
        try {
            f.startRoom()
            log.clear()
            f.transport.deliver(wire("unknown"))
            runCurrent()
            assertTrue(log.asText().contains(error))
            assertTrue(f.transport.sent.none { it is ChatAck })
            assertTrue(f.repository.messages.value.none { it.id == "unknown" })
            log.clear()
            f.repository.retryFailed()
            assertTrue(log.asText().contains(error))
            log.clear()
            f.repository.resendReadReceipts()
            assertTrue(log.asText().contains(error))
            assertTrue(f.transport.sent.none { it is ChatAck && it.read })
        } finally {
            f.dispose()
        }
    }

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
    fun `markRead in pending paged mode marks complete rows and adds stored unread to incomplete overlay`() = runTest {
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

            store.openOutcome = HistoryLoad.Loaded(messages = listOf(seed("stored")), unreadCount = 3, totalCount = 3)
            val before = store.openCalls
            f.repository.markRead()
            f.testScope.runCurrent()

            val byId = f.repository.messages.value.associateBy { it.id }
            assertEquals(MessageStatus.Read, byId["complete"]?.status)
            assertEquals(MessageStatus.Delivered, byId["incomplete"]?.status)
            assertEquals(before + 1, store.openCalls)
            assertEquals(4, f.repository.unread.value)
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
            store.unreadCountResult = 3
            f.repository.markRead()
            f.testScope.runCurrent()

            assertEquals(MessageStatus.Read, store.findById("room-a", "m1")?.status)
            assertEquals(MessageStatus.Read, f.repository.messages.value.single().status)
            assertEquals(3, f.repository.unread.value)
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
    fun `retry validates image once and rejects committing retry status failure`() = runTest {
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
            assertTrue(photo.repository.retry("photo"))
            assertEquals(1, validations)
            assertEquals("photo", photo.transport.sent.filterIsInstance<ChatMessageWire>().single().id)
            assertEquals(1, photo.transport.sent.filterIsInstance<ChatImageChunk>().size)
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
    fun `repository restarts completed receive source only on explicit start`() = runTest {
        val transport = TestTransport().apply { failNextCollection = true }
        val f = fixture(transport = transport)
        try {
            f.repository.start()
            f.repository.switchRoom("room-a")
            f.testScope.runCurrent()

            assertEquals(1, transport.collectionCount)
            assertEquals(0, transport.activeCollectors)
            transport.deliver(wire(id = "before-restart"))
            f.testScope.runCurrent()
            assertTrue(f.repository.messages.value.isEmpty())

            f.repository.start()
            f.repository.start()
            f.testScope.runCurrent()
            assertEquals(2, transport.collectionCount)
            assertEquals(1, transport.activeCollectors)

            transport.deliver(wire(id = "after-restart"))
            f.testScope.runCurrent()
            assertEquals(listOf("after-restart"), f.repository.messages.value.map { it.id })
            assertEquals(listOf("after-restart"), transport.sent.filterIsInstance<ChatAck>().map { it.id })

            f.repository.close()
            f.repository.start()
            f.testScope.runCurrent()
            assertEquals(2, transport.collectionCount)
            assertEquals(0, transport.activeCollectors)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `manual retry does not duplicate a message while its initial send is active`() = runTest {
        val transport = TestTransport()
        val gate = CompletableDeferred<Unit>()
        var holdFirstSend = true
        transport.onSend = { message ->
            if (message is ChatMessageWire && holdFirstSend) {
                holdFirstSend = false
                gate.await()
            }
        }
        val f = fixture(transport = transport, store = MemoryStore())
        try {
            f.startRoom()
            val initialSend = async(start = CoroutineStart.UNDISPATCHED) { f.repository.send("one message") }
            f.testScope.runCurrent()

            assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)
            assertFalse(f.repository.retry("gen-0"))
            assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)

            gate.complete(Unit)
            f.testScope.runCurrent()
            assertEquals(MessageStatus.Sent, initialSend.await()?.status)
        } finally {
            gate.complete(Unit)
            f.dispose()
        }
    }

    @Test
    fun `manual retry does not duplicate an active photo send`() = runTest {
        val transport = TestTransport()
        val gate = CompletableDeferred<Unit>()
        var holdFirstHeader = true
        transport.onSend = { message ->
            if (message is ChatMessageWire && holdFirstHeader) {
                holdFirstHeader = false
                gate.await()
            }
        }
        val f = fixture(transport = transport, store = MemoryStore())
        try {
            f.startRoom()
            val initialSend = async(start = CoroutineStart.UNDISPATCHED) { f.repository.sendImage("AAAA") }
            f.testScope.runCurrent()

            assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)
            assertFalse(f.repository.retry("gen-0"))
            assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)

            gate.complete(Unit)
            f.testScope.runCurrent()
            assertEquals(MessageStatus.Sent, initialSend.await()?.status)
            assertEquals(1, transport.sent.filterIsInstance<ChatImageChunk>().size)
        } finally {
            gate.complete(Unit)
            f.dispose()
        }
    }

    @Test
    fun `retry recovery scans more than two bounded pages`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = (0 until 121).map { index ->
                seed("stored-$index", isMine = true, status = MessageStatus.Failed, sentAtMillis = index.toLong())
            }.toMutableList()
        }
        var pageCalls = 0
        val paged = object : PagedMessageStore by store {
            override fun findRetryableIdsPage(
                roomId: String,
                sinceMillis: Long,
                recipientKey: String?,
                after: MessageScanCursor?,
                limit: Int,
            ): MessageScanPage<String>? {
                pageCalls += 1
                return store.findRetryableIdsPage(roomId, sinceMillis, recipientKey, after, limit)
            }
        }
        val f = fixture(store = paged)
        try {
            f.startRoom()
            f.repository.retryFailed()

            assertEquals(121, f.transport.sent.filterIsInstance<ChatMessageWire>().size)
            assertEquals(3, pageCalls)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `read receipt recovery scans more than two bounded pages`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = (0 until 121).map { index ->
                seed("read-$index", status = MessageStatus.Read, sentAtMillis = index.toLong())
            }.toMutableList()
            storedReadTargets = rooms.getValue("room-a").map { it.id to it.senderId.orEmpty() }
        }
        var pageCalls = 0
        val paged = object : PagedMessageStore by store {
            override fun findReadReceiptTargetsPage(
                roomId: String,
                after: MessageScanCursor?,
                limit: Int,
            ): MessageScanPage<Pair<String, String>>? {
                pageCalls += 1
                return store.findReadReceiptTargetsPage(roomId, after, limit)
            }
        }
        val f = fixture(store = paged)
        try {
            f.startRoom()
            f.repository.resendReadReceipts()

            assertEquals(121, f.transport.sent.filterIsInstance<ChatAck>().count { it.read })
            assertEquals(3, pageCalls)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `concurrent automatic retry scan is skipped instead of replaying a completed scan`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = listOf(
                seed("first", isMine = true, status = MessageStatus.Failed),
                seed("second", isMine = true, status = MessageStatus.Failed, sentAtMillis = 2L),
            ).toMutableList()
        }
        val transport = TestTransport()
        val gate = CompletableDeferred<Unit>()
        transport.onSend = { message ->
            if (message is ChatMessageWire && message.id == "first") gate.await()
        }
        val f = fixture(transport = transport, store = store)
        try {
            f.startRoom()
            val firstScan = async(start = CoroutineStart.UNDISPATCHED) { f.repository.retryFailed() }
            f.testScope.runCurrent()
            assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)

            f.repository.retryFailed()
            assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)

            gate.complete(Unit)
            f.testScope.runCurrent()
            firstScan.await()
            assertEquals(2, transport.sent.filterIsInstance<ChatMessageWire>().size)
        } finally {
            gate.complete(Unit)
            f.dispose()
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
