package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryTest {

    private class FakeTransport : ChatTransport {
        private val incomingFlow = MutableSharedFlow<Message>(extraBufferCapacity = 64)

        override val incoming = incomingFlow.asSharedFlow()

        val sent = mutableListOf<Message>()
        var failNextSend = false

        suspend fun deliver(message: Message) {
            incomingFlow.emit(message)
        }

        override suspend fun send(message: Message) {
            if (failNextSend) {
                failNextSend = false
                error("нет связи")
            }
            sent += message
        }
    }

    @Test
    fun `send adds own message with sent status`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "id-1" },
        )
        repository.start()
        runCurrent()

        val result = repository.send("привет")

        assertNotNull(result)
        assertEquals(MessageStatus.Sent, result?.status)
        assertEquals(1, repository.messages.value.size)
        assertTrue(repository.messages.value.single().isMine)
        assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)
    }

    @Test
    fun `empty text is not sent`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()

        val result = repository.send("   ")

        assertEquals(null, result)
        assertTrue(repository.messages.value.isEmpty())
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `incoming message increments unread and is acknowledged`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "m1", text = "хай", sentAtMillis = 500L))
        runCurrent()

        assertEquals(1, repository.unread.value)
        assertEquals(MessageStatus.Delivered, repository.messages.value.single().status)
        assertTrue(transport.sent.any { it is ChatAck && it.id == "m1" && !it.read })
    }

    @Test
    fun `mark read resets badge and sends read receipt`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "m1", text = "хай", sentAtMillis = 500L))
        runCurrent()

        repository.markRead()

        assertEquals(0, repository.unread.value)
        assertEquals(MessageStatus.Read, repository.messages.value.single().status)
        assertTrue(transport.sent.any { it is ChatAck && it.id == "m1" && it.read })
    }

    @Test
    fun `duplicate incoming message is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        val wire = ChatMessageWire(id = "same", text = "один раз", sentAtMillis = 500L)
        transport.deliver(wire)
        transport.deliver(wire)
        runCurrent()

        assertEquals(1, repository.messages.value.size)
        assertEquals(1, repository.unread.value)
    }

    @Test
    fun `read receipt updates my message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 700L },
            newId = { "mine-1" },
        )
        repository.start()
        runCurrent()

        repository.send("тест")
        transport.deliver(ChatAck(id = "mine-1", read = true))
        runCurrent()

        assertEquals(MessageStatus.Read, repository.messages.value.single().status)
    }

    @Test
    fun `failed send is marked`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 900L },
            newId = { "mine-2" },
        )
        repository.start()
        transport.failNextSend = true

        val result = repository.send("не уйдёт")

        assertEquals(MessageStatus.Failed, result?.status)
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)
    }

    @Test
    fun `photo is split into chunks and reassembled`() = runTest {
        val senderTransport = FakeTransport()
        val receiverTransport = FakeTransport()
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "img-1" },
        )
        val receiver = ChatRepository(receiverTransport, backgroundScope)

        sender.start()
        receiver.start()
        runCurrent()

        val base64 = "A".repeat(90_000)
        sender.sendImage(base64)
        runCurrent()

        // Всё, что отправил первый, отдаём второму.
        senderTransport.sent.forEach { receiverTransport.deliver(it) }
        runCurrent()

        assertEquals(base64, receiver.messages.value.single().imageBase64)
        assertEquals(MessageStatus.Sent, sender.messages.value.single().status)
    }

    @Test
    fun `messages are ordered by time`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "b", text = "второе", sentAtMillis = 2_000L))
        transport.deliver(ChatMessageWire(id = "a", text = "первое", sentAtMillis = 1_000L))
        runCurrent()

        assertEquals(listOf("a", "b"), repository.messages.value.map { it.id })
    }
}
