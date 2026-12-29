package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.test.installMainDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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

/** Additional repository coverage: read-ack target filtering, validation and retry queues. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryExtraCoverageTest {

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

    private class PagedStore : PagedMessageStore {
        val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
        var openOutcome: HistoryLoad? = null
        var failLoad = false
        var failWrites = false
        var failMarkAllRead = false
        var failMarkRead = false
        var failPending = false
        var storedReadTargets: List<Pair<String, String>> = emptyList()
        var unreadCountResult: Int? = null
        var pending: PendingChanges? = null
        var onSavePending: ((String, PendingChanges) -> Unit)? = null

        private fun records(roomId: String) = rooms.getOrPut(roomId) { mutableListOf() }

        fun seedMessages(roomId: String, vararg messages: ChatMessage) {
            records(roomId).addAll(messages)
        }

        override fun load(roomId: String): List<ChatMessage> = records(roomId).toList()
        override fun loadOutcome(roomId: String): HistoryLoad {
            val pending = openOutcome
            if (pending != null) return pending
            return if (failLoad) HistoryLoad.Error else super.loadOutcome(roomId)
        }
        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (failWrites) return false
            records(roomId).apply {
                clear()
                addAll(messages)
            }
            return true
        }
        override fun clear(): Boolean = true
        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            openOutcome?.let { return it }
            val all = records(roomId)
            val page = all.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = page.lastOrNull()?.sentAtMillis,
                hasOlder = all.size > page.size,
                totalCount = all.size,
                unreadCount = page.count { !it.isMine && !it.isSystem && it.status != MessageStatus.Read },
            )
        }
        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
            val older = records(roomId).filter { it.sentAtMillis < beforeCursor }
            val page = older.takeLast(limit)
            return HistoryLoad.Loaded(messages = page, oldestCursor = older.firstOrNull()?.sentAtMillis, totalCount = records(roomId).size)
        }
        override fun findById(roomId: String, id: String): ChatMessage? = records(roomId).firstOrNull { it.id == id }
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
            if (failMarkAllRead) return false
            records(roomId).replaceAll {
                val readable = !it.isMine && !it.isSystem && it.status != MessageStatus.Read
                if (readable && !it.hasIncompleteImage) {
                    it.copy(status = MessageStatus.Read)
                } else {
                    it
                }
            }
            return true
        }
        override fun markRead(roomId: String, ids: Set<String>): Boolean {
            if (failMarkRead) return false
            val updated = ids.mapNotNull { id ->
                findById(roomId, id)?.takeIf {
                    !it.isMine && !it.isSystem && it.status != MessageStatus.Read && !it.hasIncompleteImage
                }?.copy(status = MessageStatus.Read)
            }
            return updated.isEmpty() || upsertMessages(roomId, updated)
        }
        override fun findRetryableMine(
            roomId: String,
            sinceMillis: Long,
            recipientKey: String?,
        ): List<ChatMessage> = records(roomId).filter {
            it.isMine &&
                it.status != MessageStatus.Read &&
                (
                    it.sentAtMillis >= sinceMillis || (recipientKey != null && it.recipientKey == recipientKey)
                    )
        }
        override fun findReadReceiptTargets(roomId: String): List<Pair<String, String>> = storedReadTargets
        override fun unreadCount(roomId: String): Int? = unreadCountResult
        override fun loadPendingChanges(roomId: String): PendingChanges = pending ?: PendingChanges()
        override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
            onSavePending?.invoke(roomId, changes)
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
        val store: PagedStore = PagedStore(),
        var validImage: Boolean = true,
        var peerKey: String? = null,
        var olderPageGate: (suspend () -> Unit)? = null,
        var expectedRoom: (() -> String?)? = null,
    ) {
        val dispatcher: CoroutineDispatcher
        val scope: CoroutineScope
        var idSeq = 0
        val repository: ChatRepository

        init {
            dispatcher = testScope.installMainDispatcher()
            scope = CoroutineScope(SupervisorJob() + dispatcher)
            repository = ChatRepository(
                transport = transport,
                scope = scope,
                clock = { 10_000L },
                newId = { "gen-${idSeq++}" },
                store = store,
                localId = "me",
                isConnected = { true },
                imageDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScope.testScheduler),
                storageDispatcher = dispatcher,
                imageValidator = { validImage },
                expectedRoom = expectedRoom,
                currentPeerKey = { peerKey },
                olderPageGate = { olderPageGate?.invoke() },
            )
        }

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
        store: PagedStore = PagedStore(),
        validImage: Boolean = true,
        peerKey: String? = null,
        olderPageGate: (suspend () -> Unit)? = null,
        expectedRoom: (() -> String?)? = null,
    ) = Fixture(this, transport, store, validImage, peerKey, olderPageGate, expectedRoom)

    private fun seed(
        id: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = if (isMine) "me" else "peer",
        sentAtMillis: Long = 1_000L,
        imagePending: Boolean = false,
        imageBase64: String? = null,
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
        imagePending = imagePending,
        imageBase64 = imageBase64,
        recipientKey = recipientKey,
        reactions = reactions,
        reactionKeys = reactionKeys,
    )

    private fun incoming(
        id: String = "in-1",
        senderId: String? = "peer",
        imagePending: Boolean = false,
    ) = ChatMessageWire(
        id = id,
        text = "hello",
        sentAtMillis = 10_000L,
        senderId = senderId,
        senderKey = "peer-key",
        imageChunks = if (imagePending) 1 else null,
    )

    @Test
    fun `sendInRoom accepts matching room and rejects blank or overlong text`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            assertNull(f.repository.sendInRoom("room-a", "   "))
            assertNull(f.repository.sendInRoom("room-a", "x".repeat(ChatRepository.MAX_TEXT_CHARS + 1)))
            assertNull(f.repository.send("x".repeat(ChatRepository.MAX_TEXT_CHARS + 1)))
            val sent = f.repository.sendInRoom("room-a", "hello")
            assertNotNull(sent)
            assertEquals("hello", sent?.text)
            assertEquals(listOf("hello"), f.transport.sent.filterIsInstance<ChatMessageWire>().map { it.text })
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `receipts stop when expected room changes before the loaded room switches`() = runTest {
        var expected = "room-a"
        val f = fixture(expectedRoom = { expected })
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "m1"))
            f.transport.deliver(incoming(id = "m2"))
            runCurrent()
            f.transport.onSend = { if (it is ChatAck && it.read) expected = "room-b" }
            f.repository.markRead()
            runCurrent()
            assertEquals(1, f.transport.sent.filterIsInstance<ChatAck>().count { it.read })
            assertEquals("room-a", f.repository.historyRoom.value)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `isChatReady respects expected room and missing room`() = runTest {
        var expected: String? = "room-a"
        val f = fixture(expectedRoom = { expected })
        try {
            assertFalse("no room selected yet", f.repository.isChatReady())
            f.startRoom()
            assertTrue(f.repository.isChatReady())
            assertFalse(f.repository.isChatReady("room-b"))
            expected = "room-other"
            assertFalse(f.repository.isChatReady("room-a"))
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `notifyTyping skips when not ready or generation changes before send`() = runTest {
        var expected: String? = "room-other"
        val blocked = fixture(expectedRoom = { expected })
        try {
            blocked.startRoom()
            blocked.repository.notifyTyping()
            blocked.testScope.runCurrent()
            assertTrue(blocked.transport.sent.isEmpty())
            expected = "room-a"
        } finally {
            blocked.dispose()
        }

        val f = fixture()
        try {
            f.startRoom()
            f.repository.notifyTyping()
            f.repository.switchRoom("room-b")
            f.testScope.runCurrent()
            assertTrue(f.transport.sent.none { it is Typing })
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `markRead paged partial marks only complete ids and subtracts delta from unread`() = runTest {
        val store = PagedStore().apply {
            seedMessages("room-a", seed("complete"), seed("incomplete", imagePending = true))
            unreadCountResult = 5
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.repository.markRead()
            f.testScope.runCurrent()

            assertEquals(MessageStatus.Read, store.findById("room-a", "complete")?.status)
            assertEquals(MessageStatus.Delivered, store.findById("room-a", "incomplete")?.status)
            assertTrue("stored rows were not received in this session", f.transport.sent.none { it is ChatAck })
            assertEquals(1, f.repository.unread.value)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `markRead paged complete uses stored unread count and acknowledges all complete rows`() = runTest {
        val store = PagedStore().apply { unreadCountResult = 4 }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming("m1"))
            f.transport.deliver(incoming("m2"))
            f.testScope.runCurrent()
            f.transport.sent.clear()

            f.repository.markRead()
            f.testScope.runCurrent()

            assertEquals(MessageStatus.Read, store.findById("room-a", "m1")?.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", "m2")?.status)
            assertEquals(listOf("m1", "m2"), f.transport.sent.filterIsInstance<ChatAck>().map { it.id })
            assertEquals(4, f.repository.unread.value)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `resendReadReceipts merges memory and stored targets and stops after room switch`() = runTest {
        val store = PagedStore().apply {
            seedMessages(
                "room-a",
                seed("mem-valid", status = MessageStatus.Read),
                seed("mem-blank", status = MessageStatus.Read, senderId = " "),
                seed("mem-incomplete", status = MessageStatus.Read, imagePending = true),
                seed("stored", status = MessageStatus.Read),
            )
            storedReadTargets = listOf("stored" to "peer")
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.repository.resendReadReceipts()
            f.testScope.runCurrent()
            assertEquals(
                listOf("mem-valid", "stored"),
                f.transport.sent.filterIsInstance<ChatAck>().map { it.id },
            )

            f.transport.sent.clear()
            var switched = false
            f.transport.onSend = {
                if (!switched) {
                    switched = true
                    f.repository.switchRoom("room-b")
                    f.testScope.runCurrent()
                }
            }
            f.repository.resendReadReceipts()
            f.testScope.runCurrent()
            assertEquals(1, f.transport.sent.filterIsInstance<ChatAck>().size)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `automatic retry respects session boundary while manual retry assigns recipient`() = runTest {
        val store = PagedStore().apply {
            seedMessages("room-a", seed("legacy", isMine = true, status = MessageStatus.Failed, sentAtMillis = 1_000L))
        }
        val f = fixture(store = store, peerKey = "guest-key")
        try {
            f.startRoom()
            f.repository.retryFailed(sinceMillis = 5_000L)
            f.testScope.runCurrent()
            assertTrue(f.transport.sent.isEmpty())

            assertTrue(f.repository.retry("legacy"))
            f.testScope.runCurrent()
            assertEquals(listOf("legacy"), f.transport.sent.filterIsInstance<ChatMessageWire>().map { it.id })
            assertEquals("guest-key", store.findById("room-a", "legacy")?.recipientKey)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `retry refuses a queued message addressed to another peer`() = runTest {
        val store = PagedStore().apply {
            seedMessages("room-a", seed("old-peer", isMine = true, status = MessageStatus.Failed, recipientKey = "old-key"))
        }
        val f = fixture(store = store, peerKey = "guest-key")
        try {
            f.startRoom()
            assertFalse(f.repository.retry("old-peer"))
            f.repository.retryFailed(sinceMillis = 0L)
            f.testScope.runCurrent()
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `retry redelivers failed image header and chunks`() = runTest {
        val store = PagedStore().apply {
            seedMessages("room-a", seed("photo", isMine = true, status = MessageStatus.Failed, imageBase64 = "AAAA"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertTrue(f.repository.retry("photo"))
            f.testScope.runCurrent()

            val wire = f.transport.sent.filterIsInstance<ChatMessageWire>().single()
            assertEquals(1, wire.imageChunks)
            val chunk = f.transport.sent.filterIsInstance<ChatImageChunk>().single()
            assertEquals("AAAA", chunk.data)
            assertEquals(MessageStatus.Sent, store.findById("room-a", "photo")?.status)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `duplicate local reaction succeeds without sending another frame`() = runTest {
        val store = PagedStore().apply { seedMessages("room-a", seed("m1")) }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertTrue(f.repository.react("m1", "👍"))
            assertTrue(f.repository.react("m1", "👍"))
            assertEquals(1, f.transport.sent.filterIsInstance<Reaction>().size)
            assertEquals(mapOf("👍" to 1), store.findById("room-a", "m1")?.reactions)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `delete of unread foreign message in pending mode recomputes unread from overlay`() = runTest {
        val store = PagedStore().apply { openOutcome = HistoryLoad.Error }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming("foreign"))
            f.testScope.runCurrent()
            assertEquals(1, f.repository.unread.value)

            assertTrue(f.repository.delete("foreign"))
            assertEquals(0, f.repository.unread.value)
            assertTrue(store.pending?.deletedIds?.contains("foreign") == true)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `loadOlder rejects a second call while the first older page is in flight`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = PagedStore().apply {
            seedMessages("room-a", seed("m0", sentAtMillis = 100L), seed("m1", sentAtMillis = 1_000L))
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(seed("m1", sentAtMillis = 1_000L)),
                oldestCursor = 1_000L,
                hasOlder = true,
                totalCount = 2,
            )
        }
        val f = fixture(store = store, olderPageGate = {
            entered.complete(Unit)
            release.await()
        })
        try {
            f.startRoom()
            val first = f.testScope.async { f.repository.loadOlder() }
            entered.await()
            assertFalse(f.repository.loadOlder())
            release.complete(Unit)
            assertTrue(first.await())
            assertEquals(listOf("m0", "m1"), f.repository.messages.value.map { it.id })
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `reaction on stored record outside window merges pending base photo and read status`() = runTest {
        val store = PagedStore().apply {
            openOutcome = HistoryLoad.Error
            seedMessages(
                "room-a",
                seed("outside", imageBase64 = "AAAA", status = MessageStatus.Read),
            )
            pending = PendingChanges(messages = listOf(seed("outside", status = MessageStatus.Delivered)))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertTrue(f.repository.react("outside", "👍"))

            val updated = store.pending?.messages?.first { it.id == "outside" }
            assertEquals("AAAA", updated?.imageBase64)
            assertEquals(MessageStatus.Read, updated?.status)
            assertEquals(mapOf("👍" to 1), updated?.reactions)
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `markRead sends no acks when paged mark all read fails`() = runTest {
        val store = PagedStore().apply { failMarkAllRead = true }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming("m1"))
            f.testScope.runCurrent()
            f.transport.sent.clear()

            f.repository.markRead()
            f.testScope.runCurrent()

            assertTrue(f.transport.sent.isEmpty())
            assertEquals(MessageStatus.Delivered, f.repository.messages.value.single().status)

            store.failMarkAllRead = false
            f.repository.markRead()
            f.testScope.runCurrent()
            assertEquals(listOf("m1"), f.transport.sent.filterIsInstance<ChatAck>().map { it.id })
        } finally {
            f.dispose()
        }
    }

    @Test
    fun `delete with room switched during pending write removes record from original room`() = runTest {
        val store = PagedStore().apply { openOutcome = HistoryLoad.Error }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming("foreign"))
            f.testScope.runCurrent()
            assertEquals(1, f.repository.unread.value)

            var switched = false
            store.onSavePending = { _, _ ->
                if (!switched) {
                    switched = true
                    f.testScope.launch { f.repository.switchRoom("room-b") }
                    f.testScope.runCurrent()
                }
            }

            assertTrue(f.repository.delete("foreign"))
            f.testScope.runCurrent()
            assertEquals("room-b", f.repository.historyRoom.value)
            assertEquals(setOf("foreign"), store.pending?.deletedIds)
        } finally {
            f.dispose()
        }
    }
}
