package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatInterruptedSendTest {

    private class TestTransport : RoomTransport {
        private val events = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 128)
        override val incomingEvents: Flow<RoomIncomingEvent> = events.asSharedFlow()
        override val incoming: Flow<Message> = incomingEvents.map { it.message }
        val sent = mutableListOf<Message>()
        var forwardTo: TestTransport? = null
        var failOnCall: Int? = null
        private var calls = 0

        override suspend fun send(message: Message) {
            calls += 1
            sent += message
            forwardTo?.deliver(message)
            if (failOnCall == calls) {
                failOnCall = null
                error("sender lost before observing receipt")
            }
        }

        suspend fun deliver(message: Message) {
            events.emit(RoomIncomingEvent(null, message))
        }

        suspend fun deliverForRoom(roomId: String, message: Message) {
            events.emit(RoomIncomingEvent(roomId, message))
        }
    }

    private class FailingPagedStore : PagedMessageStore {
        var failWrites = true
        val rooms = mutableMapOf<String, MutableList<ChatMessage>>()

        override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (failWrites) return false
            rooms[roomId] = messages.toMutableList()
            return true
        }

        override fun clear(): Boolean = true

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            val messages = rooms[roomId].orEmpty()
            if (messages.isEmpty()) return HistoryLoad.Empty
            return HistoryLoad.Loaded(messages.takeLast(limit), totalCount = messages.size)
        }

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad = HistoryLoad.Empty

        override fun findById(roomId: String, id: String): ChatMessage? = rooms[roomId]?.firstOrNull { it.id == id }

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
            rooms[roomId]?.removeAll { it.id in ids }
            return true
        }

        override fun markAllRead(roomId: String): Boolean {
            rooms[roomId]?.replaceAll { if (!it.isMine) it.copy(status = MessageStatus.Read) else it }
            return true
        }

        override fun findRetryableMine(
            roomId: String,
            sinceMillis: Long,
            recipientKey: String?,
        ): List<ChatMessage> = rooms[roomId].orEmpty().filter {
            it.isMine &&
                (it.sentAtMillis >= sinceMillis || (recipientKey != null && it.recipientKey == recipientKey)) &&
                it.status in setOf(
                    MessageStatus.Failed,
                    MessageStatus.Sending,
                    MessageStatus.Sent,
                    MessageStatus.Delivered,
                )
        }
    }

    @Test
    fun `interrupted text send retry keeps one durable item and recovers sender status`() = runTest {
        val receiverTransport = TestTransport()
        val senderTransport = TestTransport().apply {
            forwardTo = receiverTransport
            failOnCall = 1
        }
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "text-1" },
            localId = "sender",
            localName = "Sender",
        )
        val receiver = ChatRepository(
            transport = receiverTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
        )
        sender.start()
        receiver.start()
        runCurrent()

        val first = sender.send("hello")
        assertEquals(MessageStatus.Failed, first?.status)
        runCurrent()

        assertEquals(1, receiver.messages.value.count { it.id == "text-1" })
        val firstAcks = receiverTransport.sent.filterIsInstance<ChatAck>().count { it.id == "text-1" && !it.read }
        assertEquals(1, firstAcks)
        assertEquals(MessageStatus.Failed, sender.messages.value.single().status)

        assertTrue(sender.retry("text-1"))
        runCurrent()
        receiverTransport.sent.filterIsInstance<ChatAck>().forEach { senderTransport.deliver(it) }
        runCurrent()

        assertEquals(1, receiver.messages.value.count { it.id == "text-1" && it.text == "hello" })
        assertEquals(
            2,
            receiverTransport.sent.filterIsInstance<ChatAck>().count { it.id == "text-1" && !it.read },
        )
        assertEquals(MessageStatus.Delivered, sender.messages.value.single().status)
    }

    @Test
    fun `sent message without receipt is retried after reconnect to same peer`() = runTest {
        val receiverTransport = TestTransport()
        // Blackhole: transport.send() завершается успешно, но кадр никуда не уходит.
        val senderTransport = TestTransport().apply { forwardTo = null }
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "sent-1" },
            localId = "sender",
            localName = "Sender",
        )
        val receiver = ChatRepository(
            transport = receiverTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
        )
        sender.start()
        receiver.start()
        runCurrent()

        val first = sender.send("hello")
        assertEquals(MessageStatus.Sent, first?.status)
        runCurrent()
        assertEquals(MessageStatus.Sent, sender.messages.value.single().status)
        assertTrue(receiver.messages.value.isEmpty())

        // «Переподключение» к тому же пиру на том же экземпляре отправителя.
        senderTransport.forwardTo = receiverTransport
        sender.retryFailed(sinceMillis = 0L)
        runCurrent()

        assertEquals(1, receiver.messages.value.count { it.id == "sent-1" })
        assertEquals(2, senderTransport.sent.filterIsInstance<ChatMessageWire>().size)
    }

    @Test
    fun `lost delivery receipt does not create duplicate after retry`() = runTest {
        val receiverTransport = TestTransport()
        val senderTransport = TestTransport().apply { forwardTo = receiverTransport }
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "sent-2" },
            localId = "sender",
            localName = "Sender",
        )
        val receiver = ChatRepository(
            transport = receiverTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
        )
        sender.start()
        receiver.start()
        runCurrent()

        assertEquals(MessageStatus.Sent, sender.send("hello")?.status)
        runCurrent()
        assertEquals(1, receiver.messages.value.count { it.id == "sent-2" })
        assertEquals(
            1,
            receiverTransport.sent.filterIsInstance<ChatAck>().count { it.id == "sent-2" && !it.read },
        )
        // Подтверждение доставки намеренно не пересылается отправителю.

        sender.retryFailed(sinceMillis = 0L)
        runCurrent()

        assertEquals(
            2,
            senderTransport.sent.filterIsInstance<ChatMessageWire>().count { it.id == "sent-2" },
        )
        assertEquals(1, receiver.messages.value.count { it.id == "sent-2" })
        assertEquals(
            2,
            receiverTransport.sent.filterIsInstance<ChatAck>().count { it.id == "sent-2" && !it.read },
        )

        receiverTransport.sent.filterIsInstance<ChatAck>().forEach { senderTransport.deliver(it) }
        runCurrent()
        assertEquals(MessageStatus.Delivered, sender.messages.value.single().status)
    }

    @Test
    fun `interrupted complete photo retry keeps one item and recovers sender status`() = runTest {
        val receiverTransport = TestTransport()
        val senderTransport = TestTransport().apply { forwardTo = receiverTransport }
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "photo-1" },
            localId = "sender",
            localName = "Sender",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        val receiver = ChatRepository(
            transport = receiverTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        sender.start()
        receiver.start()
        runCurrent()

        val base64 = "A".repeat(90_000)
        // Fail on the last forwarded chunk, after receiver storage, regardless of frame size.
        senderTransport.failOnCall = 1 + (base64.length + ChatRepository.IMAGE_SEND_CHUNK_BYTES - 1) /
            ChatRepository.IMAGE_SEND_CHUNK_BYTES
        val first = sender.sendImage(base64, caption = "caption")
        assertEquals(MessageStatus.Failed, first?.status)
        runCurrent()

        assertEquals(1, receiver.messages.value.count { it.id == "photo-1" })
        assertEquals(base64, receiver.messages.value.single().imageBase64)
        assertEquals(1, receiverTransport.sent.filterIsInstance<ChatAck>().count { it.id == "photo-1" })
        assertEquals(MessageStatus.Failed, sender.messages.value.single().status)

        assertTrue(sender.retry("photo-1"))
        runCurrent()
        receiverTransport.sent.filterIsInstance<ChatAck>().forEach { senderTransport.deliver(it) }
        runCurrent()

        assertEquals(1, receiver.messages.value.count { it.id == "photo-1" })
        assertEquals(base64, receiver.messages.value.single().imageBase64)
        assertEquals(
            2,
            receiverTransport.sent.filterIsInstance<ChatAck>().count { it.id == "photo-1" },
        )
        assertEquals(MessageStatus.Delivered, sender.messages.value.single().status)
    }

    @Test
    fun `duplicate is acknowledged only for a matching durable record in the current room`() = runTest {
        val transport = TestTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
            expectedRoom = { "room-a" },
        )
        repository.start()
        repository.switchRoom("room-a")
        repository.activateRoom()
        runCurrent()

        val wire = ChatMessageWire(
            id = "durable-1",
            text = "stored",
            sentAtMillis = 1_000L,
            senderId = "sender",
            senderKey = "sender-key",
        )
        transport.deliverForRoom("room-a", wire)
        runCurrent()
        assertEquals(1, transport.sent.filterIsInstance<ChatAck>().count { it.id == "durable-1" })

        // Wrong key, wrong text, or another room must not produce a receipt.
        transport.deliverForRoom("room-a", wire.copy(senderKey = "other-key"))
        transport.deliverForRoom("room-a", wire.copy(text = "changed"))
        transport.deliverForRoom("room-b", wire)
        runCurrent()
        assertEquals(1, transport.sent.filterIsInstance<ChatAck>().count { it.id == "durable-1" })

        transport.deliverForRoom("room-a", wire)
        runCurrent()
        assertEquals(2, transport.sent.filterIsInstance<ChatAck>().count { it.id == "durable-1" })
        assertEquals(1, repository.messages.value.count { it.id == "durable-1" })
    }

    @Test
    fun `incomplete photo is not acknowledged until all chunks form a durable photo`() = runTest {
        val transport = TestTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        val header = ChatMessageWire(
            id = "partial-photo",
            text = "caption",
            sentAtMillis = 1_000L,
            imageChunks = 2,
            senderId = "sender",
            senderKey = "sender-key",
        )
        transport.deliver(header)
        transport.deliver(
            ChatImageChunk(
                messageId = "partial-photo",
                index = 0,
                total = 2,
                data = "AAA",
                senderId = "sender",
                senderKey = "sender-key",
            ),
        )
        runCurrent()
        assertTrue(transport.sent.filterIsInstance<ChatAck>().none { it.id == "partial-photo" })
        assertEquals(null, repository.messages.value.single().imageBase64)

        // A retried header must not reset pending state or emit a receipt early.
        transport.deliver(header)
        runCurrent()
        assertTrue(transport.sent.filterIsInstance<ChatAck>().none { it.id == "partial-photo" })

        transport.deliver(
            ChatImageChunk(
                messageId = "partial-photo",
                index = 1,
                total = 2,
                data = "BBB",
                senderId = "sender",
                senderKey = "sender-key",
            ),
        )
        runCurrent()
        assertEquals(1, repository.messages.value.count { it.id == "partial-photo" })
        assertEquals("AAABBB", repository.messages.value.single().imageBase64)
        assertEquals(1, transport.sent.filterIsInstance<ChatAck>().count { it.id == "partial-photo" })
    }

    @Test
    fun `markRead does not acknowledge incomplete photo`() = runTest {
        val transport = TestTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            localId = "receiver",
            localName = "Receiver",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "partial-photo",
                text = "caption",
                sentAtMillis = 1_000L,
                imageChunks = 2,
                senderId = "sender",
                senderKey = "sender-key",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "partial-photo",
                index = 0,
                total = 2,
                data = "AAA",
                senderId = "sender",
                senderKey = "sender-key",
            ),
        )
        runCurrent()
        assertEquals(1, repository.pendingImageCount())
        assertTrue(transport.sent.filterIsInstance<ChatAck>().none { it.id == "partial-photo" })

        // Открытый чат вызывает markRead() при изменении списка — между фрагментами.
        repository.markRead()
        runCurrent()

        assertTrue(
            transport.sent.filterIsInstance<ChatAck>().none { it.id == "partial-photo" && it.read },
        )
        assertEquals(MessageStatus.Delivered, repository.messages.value.single().status)
        assertEquals(1, repository.unread.value)

        transport.deliver(
            ChatImageChunk(
                messageId = "partial-photo",
                index = 1,
                total = 2,
                data = "BBB",
                senderId = "sender",
                senderKey = "sender-key",
            ),
        )
        runCurrent()
        assertEquals("AAABBB", repository.messages.value.single().imageBase64)
        assertEquals(
            1,
            transport.sent.filterIsInstance<ChatAck>().count { it.id == "partial-photo" && !it.read },
        )

        repository.markRead()
        runCurrent()
        assertTrue(
            transport.sent.any { it is ChatAck && it.id == "partial-photo" && it.read },
        )
    }

    @Test
    fun `delayed delivered receipt after read does not downgrade sender status`() = runTest {
        val senderTransport = TestTransport()
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "read-1" },
            localId = "sender",
            localName = "Sender",
        )
        sender.start()
        runCurrent()
        sender.send("hello")
        runCurrent()

        senderTransport.deliver(ChatAck(id = "read-1", read = true, senderId = "receiver", to = "sender"))
        runCurrent()
        assertEquals(MessageStatus.Read, sender.messages.value.single().status)

        senderTransport.deliver(ChatAck(id = "read-1", read = false, senderId = "receiver", to = "sender"))
        runCurrent()
        assertEquals(MessageStatus.Read, sender.messages.value.single().status)
    }

    @Test
    fun `storage failure suppresses receipt until the durable record is written`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val transport = TestTransport()
            val store = FailingPagedStore()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 1_000L },
                localId = "receiver",
                localName = "Receiver",
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()

            val wire = ChatMessageWire(
                id = "storage-1",
                text = "persist me",
                sentAtMillis = 1_000L,
                senderId = "sender",
                senderKey = "sender-key",
            )
            transport.deliverForRoom("room-a", wire)
            runCurrent()
            assertTrue(repository.messages.value.none { it.id == "storage-1" })
            assertTrue(transport.sent.filterIsInstance<ChatAck>().none { it.id == "storage-1" })

            store.failWrites = false
            transport.deliverForRoom("room-a", wire)
            runCurrent()
            assertEquals(1, repository.messages.value.count { it.id == "storage-1" })
            assertEquals(1, transport.sent.filterIsInstance<ChatAck>().count { it.id == "storage-1" })
            assertFalse(transport.sent.filterIsInstance<ChatAck>().single().read)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
