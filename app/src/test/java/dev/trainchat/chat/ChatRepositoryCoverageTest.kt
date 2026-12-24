package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import dev.trainchat.test.installMainDispatcher
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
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

/** Targets repository validation, failure rollback, paging guards and ack filtering. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryCoverageTest {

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

    private class MemoryStore : MessageStore {
        val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
        var pending: PendingChanges? = null
        var failPending = false
        var failSave = false
        var failLoad = false
        var onSavePending: ((String) -> Boolean)? = null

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
            onSavePending?.let { return it(roomId) }
            if (failPending) return false
            pending = changes
            return true
        }

        override fun clearPending(roomId: String): Boolean {
            pending = null
            return true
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
        var storedReadTargets: List<Pair<String, String>> = emptyList()
        var unreadCountResult: Int? = null
        var pending: PendingChanges? = null
        var failPending = false

        private fun records(roomId: String) = rooms.getOrPut(roomId) { mutableListOf() }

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

        override fun clear(): Boolean = true

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            openOutcome?.let { return it }
            val all = records(roomId)
            val page = all.takeLast(limit)
            val cursor = all.lastOrNull()?.sentAtMillis
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = cursor,
                hasOlder = openHasOlder ?: (all.size > page.size),
                totalCount = all.size,
            )
        }

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
            olderOutcome?.let { return it }
            val older = records(roomId).filter { it.sentAtMillis < beforeCursor }
            val page = older.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = older.firstOrNull()?.sentAtMillis,
                hasOlder = older.size > page.size,
                totalCount = records(roomId).size,
            )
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
                if (!it.isMine && !it.isSystem && !it.hasIncompleteImage) it.copy(status = MessageStatus.Read) else it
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
                (
                    it.sentAtMillis >= sinceMillis || (recipientKey != null && it.recipientKey == recipientKey)
                    )
        }

        override fun findReadReceiptTargets(roomId: String): List<Pair<String, String>> = storedReadTargets

        override fun unreadCount(roomId: String): Int? = unreadCountResult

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
        val clockValue: Long = 10_000L,
        var validImage: Boolean = true,
        var peerKey: String? = null,
        var olderPageGate: (suspend () -> Unit)? = null,
        var activationGate: (suspend () -> Unit)? = null,
        maxTrackedIds: Int = 64,
        localId: String = "me",
        expectedRoom: (() -> String?)? = null,
        signingRoomId: () -> String = { "" },
    ) {
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        var idSeq = 0
        val repository = ChatRepository(
            transport = transport,
            scope = scope,
            clock = { clockValue },
            newId = { "gen-${idSeq++}" },
            store = store,
            localId = localId,
            isConnected = { true },
            imageDispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScope.testScheduler),
            storageDispatcher = dispatcher,
            imageValidator = { validImage },
            maxTrackedIds = maxTrackedIds,
            expectedRoom = expectedRoom,
            signingRoomId = signingRoomId,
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
        }
    }

    private lateinit var dispatcher: CoroutineDispatcher

    private fun TestScope.fixture(
        transport: TestTransport = TestTransport(),
        store: MessageStore? = null,
        clockValue: Long = 10_000L,
        validImage: Boolean = true,
        peerKey: String? = null,
        olderPageGate: (suspend () -> Unit)? = null,
        activationGate: (suspend () -> Unit)? = null,
        maxTrackedIds: Int = 64,
        localId: String = "me",
        expectedRoom: (() -> String?)? = null,
        signingRoomId: () -> String = { "" },
    ): Fixture {
        dispatcher = installMainDispatcher()
        return Fixture(
            testScope = this,
            transport = transport,
            store = store,
            clockValue = clockValue,
            validImage = validImage,
            peerKey = peerKey,
            olderPageGate = olderPageGate,
            activationGate = activationGate,
            maxTrackedIds = maxTrackedIds,
            localId = localId,
            expectedRoom = expectedRoom,
            signingRoomId = signingRoomId,
        )
    }

    private fun incoming(
        id: String = "in-1",
        text: String = "hello",
        senderId: String? = "peer",
        senderKey: String? = "peer-key",
        imageBase64: String? = null,
        imageChunks: Int? = null,
    ) = ChatMessageWire(
        id = id,
        text = text,
        sentAtMillis = 10_000L,
        senderId = senderId,
        senderKey = senderKey,
        imageBase64 = imageBase64,
        imageChunks = imageChunks,
    )

    private fun seed(
        id: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = if (isMine) "me" else "peer",
        sentAtMillis: Long = 1_000L,
        imageBase64: String? = null,
        imagePending: Boolean = false,
        isSystem: Boolean = false,
        recipientKey: String? = null,
        reactions: Map<String, Int> = emptyMap(),
        reactionKeys: List<String> = emptyList(),
    ): ChatMessage = ChatMessage(
        id = id,
        text = "seed $id",
        sentAtMillis = sentAtMillis,
        isMine = isMine,
        status = status,
        senderId = senderId,
        senderKey = if (isMine) "me-key" else "peer-key",
        imageBase64 = imageBase64,
        imagePending = imagePending,
        isSystem = isSystem,
        recipientKey = recipientKey,
        reactions = reactions,
        reactionKeys = reactionKeys,
    )

    @Test
    fun `constructor rejects invalid maxTrackedIds and localId`() {
        val transport = TestTransport()
        val scope = CoroutineScope(SupervisorJob())
        try {
            assertNotNull(
                runCatching {
                    ChatRepository(transport, scope, maxTrackedIds = 0)
                }.exceptionOrNull(),
            )
            assertNotNull(
                runCatching {
                    ChatRepository(transport, scope, localId = " ")
                }.exceptionOrNull(),
            )
            assertNotNull(
                runCatching {
                    ChatRepository(transport, scope, localId = "x".repeat(129))
                }.exceptionOrNull(),
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `loadOlder and retryOlder are no-ops without a paged store`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            assertFalse(f.repository.loadOlder())
            assertFalse(f.repository.retryOlder())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `loadOlder returns false when there is no cursor or older page`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("m0", sentAtMillis = 500L),
                seed("m1", sentAtMillis = 1_000L),
            )
            openHasOlder = true
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertTrue(f.repository.loadOlder())
            assertEquals(listOf("m0", "m1"), f.repository.messages.value.map { it.id })
            assertFalse(f.repository.hasOlder.value)
            assertFalse(f.repository.loadOlder())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `loadOlder empty outcome clears hasOlder and returns true`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("m0", sentAtMillis = 500L),
                seed("m1", sentAtMillis = 1_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(seed("m1", sentAtMillis = 1_000L)),
                oldestCursor = 1_000L,
                hasOlder = true,
                totalCount = 2,
            )
            olderOutcome = HistoryLoad.Empty
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertTrue(f.repository.hasOlder.value)

            assertTrue(f.repository.loadOlder())

            assertFalse(f.repository.hasOlder.value)
            assertFalse(f.repository.olderHistoryIssue.value)
            assertEquals(listOf("m1"), f.repository.messages.value.map { it.id })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `loadOlder error marks older issue and retryOlder reloads when store recovers`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("m0", sentAtMillis = 500L),
                seed("m1", sentAtMillis = 1_000L),
            )
            openHasOlder = true
            olderOutcome = HistoryLoad.Error
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertFalse(f.repository.loadOlder())
            assertTrue(f.repository.olderHistoryIssue.value)
            assertFalse(f.repository.hasOlder.value)
            assertFalse(f.repository.retryOlder())

            store.olderOutcome = null
            assertTrue(f.repository.retryOlder())
            assertFalse(f.repository.olderHistoryIssue.value)
            assertEquals(listOf("m0", "m1"), f.repository.messages.value.map { it.id })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `loadOlder discards page when a same-generation mutation occurs during gate`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("m0", sentAtMillis = 500L),
                seed("m1", sentAtMillis = 1_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(seed("m1", sentAtMillis = 1_000L)),
                oldestCursor = 1_000L,
                hasOlder = true,
                totalCount = 2,
            )
        }
        val f = fixture(
            store = store,
            olderPageGate = {
                entered.complete(Unit)
                release.await()
            },
        )
        try {
            f.startRoom()
            val older = f.testScope.async { f.repository.loadOlder() }
            entered.await()
            val mutation = f.testScope.async { f.repository.send("newer") }
            f.testScope.runCurrent()
            assertNotNull(mutation.await())
            release.complete(Unit)
            assertFalse(older.await())
            assertTrue(f.repository.messages.value.none { it.id == "m0" })
            assertTrue(f.repository.hasOlder.value)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendImage rejects blank and oversized base64`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            assertNull(f.repository.sendImage(" "))
            assertNull(f.repository.sendImage("A".repeat(ChatRepository.MAX_IMAGE_BASE64 + 1)))
            assertTrue(f.repository.messages.value.isEmpty())
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendImage marks failed when validator rejects photo`() = runTest {
        val f = fixture(validImage = false)
        try {
            f.startRoom()
            val result = f.repository.sendImage("AAAA")

            assertEquals(MessageStatus.Failed, result?.status)
            assertEquals(MessageStatus.Failed, f.repository.messages.value.single().status)
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendImage fails when room changes before chunks are transmitted`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            var headerSent = false
            f.transport.onSend = { message ->
                if (message is ChatMessageWire && !headerSent) {
                    headerSent = true
                    f.repository.switchRoom("room-b")
                    f.testScope.runCurrent()
                }
            }

            val result = f.repository.sendImage("AAAA")

            assertEquals(MessageStatus.Failed, result?.status)
            assertTrue(f.transport.sent.none { it is ChatImageChunk })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendImage propagates cancellation and marks message failed`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.onSend = { throw CancellationException("cancelled mid-image") }

            val error = runCatching { f.repository.sendImage("AAAA") }.exceptionOrNull()
            assertTrue(error is CancellationException)
            runCurrent()
            assertEquals(MessageStatus.Failed, f.repository.messages.value.single().status)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `edit rejects empty too-long unknown foreign and photo messages`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("photo", isMine = true, imageBase64 = "AAAA"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertFalse(f.repository.edit("gen-0", ""))
            assertFalse(f.repository.edit("gen-0", "x".repeat(ChatRepository.MAX_TEXT_CHARS + 1)))
            assertFalse(f.repository.edit("unknown", "valid"))
            assertFalse(f.repository.edit("photo", "valid"))
            assertTrue(f.transport.sent.none { it is ChatEdit })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `edit restores previous text when transport fails`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            val sent = f.repository.send("before")!!
            f.transport.onSend = { if (it is ChatEdit) error("send failed") }

            assertFalse(f.repository.edit(sent.id, "after"))

            assertEquals("before", f.repository.messages.value.single().text)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `edit restores previous text on cancellation`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            val sent = f.repository.send("before")!!
            f.transport.onSend = { if (it is ChatEdit) throw CancellationException("cancelled") }

            val error = runCatching { f.repository.edit(sent.id, "after") }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertEquals("before", f.repository.messages.value.single().text)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `edit rollback is skipped when room changes during send`() = runTest {
        val store = PagedMemoryStore()
        val f = fixture(store = store)
        try {
            f.startRoom()
            val sent = f.repository.send("before")!!
            f.transport.onSend = { message ->
                if (message is ChatEdit) {
                    f.repository.switchRoom("room-b")
                    f.testScope.runCurrent()
                }
            }

            assertFalse(f.repository.edit(sent.id, "after"))

            assertEquals("after", store.findById("room-a", sent.id)?.text)
            assertTrue(f.repository.messages.value.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `edit rollback is skipped when persistence fails during restoration`() = runTest {
        val store = PagedMemoryStore()
        val f = fixture(store = store)
        try {
            f.startRoom()
            val sent = f.repository.send("before")!!
            var failedOnce = false
            f.transport.onSend = { message ->
                if (message is ChatEdit && !failedOnce) {
                    failedOnce = true
                    store.failWrites = true
                    error("send failed")
                }
            }

            assertFalse(f.repository.edit(sent.id, "after"))

            assertEquals("after", store.findById("room-a", sent.id)?.text)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `react rejects blank and overlong emoji and unknown message`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            assertFalse(f.repository.react("m1", " "))
            assertFalse(f.repository.react("m1", "123456789"))
            assertFalse(f.repository.react("unknown", "👍"))
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `react rolls back local count when send fails`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { if (it is Reaction) error("send failed") }

            assertFalse(f.repository.react("m1", "👍"))

            assertTrue(f.repository.messages.value.single().reactions.isEmpty())
            assertTrue(f.repository.messages.value.single().reactionKeys.isEmpty())
            assertEquals(0, f.repository.trackedReactionCount())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `react rolls back on cancellation and clears dedup`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { if (it is Reaction) throw CancellationException("cancelled") }

            val error = runCatching { f.repository.react("m1", "👍") }.exceptionOrNull()
            assertTrue(error is CancellationException)
            runCurrent()
            assertTrue(f.repository.messages.value.single().reactions.isEmpty())
            assertEquals(0, f.repository.trackedReactionCount())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `rollbackReaction is skipped when room or message is gone`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1"))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { message ->
                if (message is Reaction) {
                    f.repository.switchRoom("room-b")
                    f.testScope.runCurrent()
                }
            }

            assertFalse(f.repository.react("m1", "👍"))
            runCurrent()
            assertEquals(mapOf("👍" to 1), store.findById("room-a", "m1")?.reactions)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `react rejects when reaction limit is reached`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("full-keys", reactionKeys = (0 until ChatRepository.MAX_REACTION_KEYS).map { "k$it" }),
                seed("full-counts", reactions = (0 until ChatRepository.MAX_REACTION_KEYS).associate { "e$it" to 1 }),
            )
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertFalse(f.repository.react("full-keys", "👍"))
            assertFalse(f.repository.react("full-counts", "🎉"))
            assertTrue(f.transport.sent.none { it is Reaction })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retry rejects ineligible status and unknown id`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("read", isMine = true, status = MessageStatus.Read))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertFalse(f.repository.retry("unknown"))
            assertFalse(f.repository.retry("read"))
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retryInSession respects sinceMillis cutoff for legacy records`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("old", isMine = true, status = MessageStatus.Failed, sentAtMillis = 1_000L),
                seed("fresh", isMine = true, status = MessageStatus.Failed, sentAtMillis = 9_000L),
            )
        }
        val f = fixture(store = store, peerKey = "guest-key")
        try {
            f.startRoom()
            f.repository.retryFailed(sinceMillis = 5_000L)
            runCurrent()

            assertEquals(listOf("fresh"), f.transport.sent.filterIsInstance<ChatMessageWire>().map { it.id })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retry rejects recipient mismatch and invalid image`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("other-peer", isMine = true, status = MessageStatus.Failed, recipientKey = "old-key"),
                seed("bad-image", isMine = true, status = MessageStatus.Failed, imageBase64 = "AAAA"),
            )
        }
        val f = fixture(store = store, peerKey = "guest-key", validImage = false)
        try {
            f.startRoom()
            assertFalse(f.repository.retry("other-peer"))
            assertFalse(f.repository.retry("bad-image"))
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retry redelivers message addressed to current peer even across sessions`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed(
                    "queued",
                    isMine = true,
                    status = MessageStatus.Failed,
                    sentAtMillis = 1_000L,
                    recipientKey = "guest-key",
                ),
            )
        }
        val f = fixture(store = store, peerKey = "guest-key")
        try {
            f.startRoom()
            f.repository.retryFailed(sinceMillis = 5_000L)
            runCurrent()

            assertEquals(listOf("queued"), f.transport.sent.filterIsInstance<ChatMessageWire>().map { it.id })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retry cancels and fails on transport error`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true, status = MessageStatus.Failed))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { throw CancellationException("cancelled retry") }
            val error = runCatching { f.repository.retry("m1") }.exceptionOrNull()
            assertTrue(error is CancellationException)
            runCurrent()
            assertEquals(MessageStatus.Failed, store.findById("room-a", "m1")?.status)

            f.transport.onSend = { error("send failed") }
            assertFalse(f.repository.retry("m1"))
            assertEquals(MessageStatus.Failed, store.findById("room-a", "m1")?.status)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete of inactive room still removes record from original room`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { message ->
                if (message is ChatDelete) {
                    f.repository.switchRoom("room-b")
                    f.testScope.runCurrent()
                }
            }

            assertTrue(f.repository.delete("m1"))
            assertNull(store.findById("room-a", "m1"))
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete during clear of active room removes message from window`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { message ->
                if (message is ChatDelete) {
                    f.repository.clear()
                    f.testScope.runCurrent()
                }
            }

            assertTrue(f.repository.delete("m1"))
            assertNull(store.findById("room-a", "m1"))
            assertTrue(f.repository.messages.value.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete failed transport send leaves message intact`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { if (it is ChatDelete) error("send failed") }

            assertFalse(f.repository.delete("m1"))
            assertNotNull(f.repository.messages.value.firstOrNull { it.id == "m1" })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `markRead filters blank sender ids and incomplete photos from acks`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "blank-sender", senderId = " "))
            f.transport.deliver(incoming(id = "incomplete", imageChunks = 1, senderKey = "peer-key"))
            f.transport.deliver(incoming(id = "complete"))
            runCurrent()
            f.transport.sent.clear()

            f.repository.markRead()
            runCurrent()

            val acks = f.transport.sent.filterIsInstance<ChatAck>().filter { it.read }
            assertEquals(listOf("complete"), acks.map { it.id })
            assertEquals(MessageStatus.Read, f.repository.messages.value.first { it.id == "complete" }.status)
            assertEquals(MessageStatus.Delivered, f.repository.messages.value.first { it.id == "incomplete" }.status)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `markRead stops sending acks when room switches mid-batch`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "m1"))
            f.transport.deliver(incoming(id = "m2"))
            runCurrent()
            var ackCalls = 0
            f.transport.onSend = { message ->
                if (message is ChatAck) {
                    ackCalls += 1
                    if (ackCalls == 1) {
                        f.repository.switchRoom("room-b")
                        f.testScope.runCurrent()
                    }
                }
            }

            f.repository.markRead()
            runCurrent()

            assertEquals(1, ackCalls)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `resendReadReceipts filters memory and stored targets`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("mem-valid", status = MessageStatus.Read, senderId = "peer"),
                seed("mem-blank", status = MessageStatus.Read, senderId = " "),
                seed("mem-system", status = MessageStatus.Read, isSystem = true, senderId = "peer"),
                seed("mem-incomplete", status = MessageStatus.Read, imagePending = true, senderId = "peer"),
                seed("stored", status = MessageStatus.Read, senderId = "peer"),
            )
            storedReadTargets = listOf("stored" to "peer")
        }
        val f = fixture(store = store)
        try {
            f.startRoom()

            f.repository.resendReadReceipts()
            runCurrent()

            assertEquals(listOf("mem-valid", "stored"), f.transport.sent.filterIsInstance<ChatAck>().map { it.id })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `markRead and resendReadReceipts are no-ops before room is ready`() = runTest {
        val f = fixture(expectedRoom = { "room-a" })
        try {
            f.repository.start()
            runCurrent()
            assertFalse(f.repository.isChatReady())
            f.repository.markRead()
            f.repository.resendReadReceipts()
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `failed pending write rejects mutations while remaining in pending mode`() = runTest {
        val store = MemoryStore().apply {
            failLoad = true
            failPending = true
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertNull(f.repository.send("not durable"))
            assertTrue(f.transport.sent.none { it is ChatMessageWire })
            assertFalse(f.repository.edit("gen-0", "text"))

            store.failPending = false
            assertNotNull(f.repository.send("durable"))
            assertNotNull(store.pending)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending write rejects mutation when session becomes stale`() = runTest {
        val store = MemoryStore().apply { failLoad = true }
        val f = fixture(store = store)
        try {
            f.startRoom()
            store.onSavePending = { room ->
                f.testScope.launch { f.repository.switchRoom("room-b") }
                false
            }

            assertNull(f.repository.send("in-flight"))
            runCurrent()
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending mode mark read and delete respect overlay failures`() = runTest {
        val store = MemoryStore().apply { failLoad = true }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "m1", senderId = "peer"))
            runCurrent()
            f.repository.markRead()
            runCurrent()
            assertNotNull(store.pending)
            assertEquals(setOf("m1"), store.pending?.readIds)

            store.failPending = true
            assertFalse(f.repository.delete("m1"))
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `history ready is false when history issue is switch`() = runTest {
        val store = MemoryStore()
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertNotNull(f.repository.send("queued"))
            assertTrue(f.repository.isChatReady())

            store.failSave = true
            f.repository.switchRoom("room-b")
            f.testScope.runCurrent()
            assertFalse("failed old-room snapshot blocks readiness", f.repository.isChatReady())
            assertEquals("room-a", f.repository.historyRoom.value)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `notifyTyping is throttled and sends stop frame after delay`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.repository.notifyTyping()
            f.repository.notifyTyping()
            f.testScope.runCurrent()
            assertEquals(1, f.transport.sent.filterIsInstance<dev.trainchat.proto.Typing>().size)

            f.testScope.testScheduler.advanceTimeBy(ChatRepository.TYPING_STOP_MS)
            f.testScope.runCurrent()
            val typing = f.transport.sent.filterIsInstance<dev.trainchat.proto.Typing>()
            assertEquals(2, typing.size)
            assertFalse(typing.last().active)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `ack with read status is not downgraded and failed status is unchanged`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("read", isMine = true, status = MessageStatus.Read),
                seed("failed", isMine = true, status = MessageStatus.Failed),
                seed("sent", isMine = true, status = MessageStatus.Sent),
            )
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(ChatAck(id = "read", senderId = "peer", to = "me", read = false))
            f.transport.deliver(ChatAck(id = "failed", senderId = "peer", to = "me", read = true))
            f.transport.deliver(ChatAck(id = "sent", senderId = "peer", to = "me", read = true))
            runCurrent()

            assertEquals(MessageStatus.Read, store.findById("room-a", "read")?.status)
            assertEquals(MessageStatus.Failed, store.findById("room-a", "failed")?.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", "sent")?.status)
            assertEquals(MessageStatus.Read, f.repository.messages.value.first { it.id == "sent" }.status)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `duplicate incoming retry restores read status for duplicate photo header`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "photo", imageBase64 = "AAAA"))
            runCurrent()
            f.repository.markRead()
            runCurrent()
            f.transport.sent.clear()

            f.transport.deliver(incoming(id = "photo", imageChunks = 1))
            runCurrent()
            val ack = f.transport.sent.filterIsInstance<ChatAck>().single()
            assertEquals("photo", ack.id)
            assertTrue(ack.read)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendInRoom rejects blank or mismatched room`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            assertNull(f.repository.sendInRoom("", "text"))
            assertNull(f.repository.sendInRoom("room-other", "text"))
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `send fails when paged commit fails or transport throws`() = runTest {
        val store = PagedMemoryStore()
        val f = fixture(store = store)
        try {
            f.startRoom()
            store.failWrites = true
            assertNull(f.repository.send("not durable"))
            assertTrue(f.transport.sent.isEmpty())

            store.failWrites = false
            f.transport.onSend = { if (it is ChatMessageWire) error("offline") }
            val result = f.repository.send("failed wire")
            assertEquals(MessageStatus.Failed, result?.status)
            assertEquals(MessageStatus.Failed, f.repository.messages.value.single().status)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `sendImage fails when paged commit fails or room stales before chunks`() = runTest {
        val store = PagedMemoryStore()
        val f = fixture(store = store)
        try {
            f.startRoom()
            store.failWrites = true
            assertNull(f.repository.sendImage("AAAA"))
            assertTrue(f.transport.sent.isEmpty())
            store.failWrites = false
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }

        var signingCalls = 0
        lateinit var stale: Fixture
        stale = fixture(signingRoomId = {
            signingCalls += 1
            if (signingCalls == 2) {
                stale.testScope.launch { stale.repository.switchRoom("room-b") }
                stale.testScope.runCurrent()
            }
            ""
        })
        try {
            stale.startRoom()
            val result = stale.repository.sendImage("AAAA")
            assertEquals(MessageStatus.Failed, result?.status)
            assertTrue(stale.transport.sent.none { it is ChatImageChunk })
        } finally {
            stale.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `edit and react on a stored record outside the loaded window`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = (0 until 60).map {
                seed("m$it", isMine = it <= 1, sentAtMillis = 1_000L + it)
            }.toMutableList()
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            assertTrue(f.repository.edit("m0", "edited older"))
            assertEquals("edited older", store.findById("room-a", "m0")?.text)

            assertTrue(f.repository.react("m1", "👍"))
            assertEquals(mapOf("👍" to 1), store.findById("room-a", "m1")?.reactions)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `rollbackReaction decrements count when another sender already reacted`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(
                seed("m1", reactions = mapOf("👍" to 1), reactionKeys = listOf("peer|m1|👍")),
            )
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { if (it is Reaction) error("send failed") }

            assertFalse(f.repository.react("m1", "👍"))
            assertEquals(mapOf("👍" to 1), f.repository.messages.value.single().reactions)
            assertTrue(f.repository.messages.value.single().reactionKeys.none { it.startsWith("me|") })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete of unread foreign message decreases unread without sending frame`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "foreign"))
            runCurrent()
            assertEquals(1, f.repository.unread.value)

            assertTrue(f.repository.delete("foreign"))
            assertEquals(0, f.repository.unread.value)
            assertTrue(f.transport.sent.none { it is ChatDelete })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete of own message propagates cancellation`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.onSend = { if (it is ChatDelete) throw CancellationException("cancelled") }

            val error = runCatching { f.repository.delete("m1") }.exceptionOrNull()
            assertTrue(error is CancellationException)
            assertNotNull(f.repository.messages.value.firstOrNull { it.id == "m1" })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `markRead skips acks when paged read persistence fails`() = runTest {
        val store = PagedMemoryStore()
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "m1"))
            runCurrent()
            f.transport.sent.clear()
            store.failMarkAllRead = true
            f.repository.markRead()
            runCurrent()
            assertTrue(f.transport.sent.isEmpty())

            store.failMarkAllRead = false
            f.repository.markRead()
            runCurrent()
            assertEquals(listOf("m1"), f.transport.sent.filterIsInstance<ChatAck>().map { it.id })
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `markRead in pending mode with paged store uses overlay read count`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("stored", senderId = "peer"))
            openOutcome = HistoryLoad.Error
            unreadCountResult = 3
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "fresh"))
            runCurrent()

            f.repository.markRead()
            runCurrent()

            assertEquals(0, f.repository.unread.value)
            assertNotNull(store.pending)
            assertEquals(setOf("fresh"), store.pending?.readIds)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retryInSession succeeds for delivered status via automatic retry`() = runTest {
        val store = PagedMemoryStore().apply {
            rooms["room-a"] = mutableListOf(seed("m1", isMine = true, status = MessageStatus.Delivered))
        }
        val f = fixture(store = store)
        try {
            f.startRoom()
            f.repository.retryFailed(sinceMillis = 0L)
            runCurrent()

            assertEquals(listOf("m1"), f.transport.sent.filterIsInstance<ChatMessageWire>().map { it.id })
            assertEquals(MessageStatus.Delivered, store.findById("room-a", "m1")?.status)
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `close is idempotent and stop typing after close sends nothing`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.repository.notifyTyping()
            runCurrent()
            f.repository.close()
            f.repository.close()
            f.transport.sent.clear()
            f.testScope.testScheduler.advanceTimeBy(ChatRepository.TYPING_STOP_MS)
            f.testScope.runCurrent()
            assertTrue(f.transport.sent.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `clear resets pending images and tracked ids`() = runTest {
        val f = fixture()
        try {
            f.startRoom()
            f.transport.deliver(incoming(id = "photo", imageChunks = 1))
            runCurrent()
            assertEquals(1, f.repository.pendingImageCount())
            assertEquals(1, f.repository.trackedSeenIdCount())

            f.repository.clear()
            runCurrent()
            assertEquals(0, f.repository.pendingImageCount())
            assertEquals(0, f.repository.trackedSeenIdCount())
            assertTrue(f.repository.messages.value.isEmpty())
        } finally {
            f.dispose()
            Dispatchers.resetMain()
        }
    }
}
