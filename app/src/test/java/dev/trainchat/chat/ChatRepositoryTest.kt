package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.test.installMainDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryTest {

    @Test
    fun `notification reply for another room is rejected`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport = transport, scope = backgroundScope)
        repository.start()
        repository.switchRoom("room-current")
        runCurrent()

        val result = repository.sendInRoom("room-old", "stale reply")

        assertEquals(null, result)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `notification reply for the active room is delivered`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport = transport, scope = backgroundScope)
        repository.start()
        repository.switchRoom("room-current")
        runCurrent()

        val result = repository.sendInRoom("room-current", "fresh reply")

        assertNotNull(result)
        assertEquals(1, transport.sent.size)
    }

    @Test
    fun `tagged incoming frame from previous room is discarded`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport = transport, scope = backgroundScope)
        repository.start()
        repository.switchRoom("room-a")
        runCurrent()
        repository.switchRoom("room-b")
        runCurrent()

        transport.deliverForRoom(
            "room-a",
            ChatMessageWire(id = "stale", text = "old room", sentAtMillis = 1_000L),
        )
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
        assertTrue(transport.sent.none { it is ChatAck && it.id == "stale" })
    }

    @Test
    fun `production readiness stays false until a room has been selected`() = runTest {
        var expectedRoom: String? = null
        val repository = ChatRepository(
            transport = FakeTransport(),
            scope = backgroundScope,
            expectedRoom = { expectedRoom },
        )

        assertFalse(repository.isChatReady())
        expectedRoom = "room-1"
        repository.switchRoom("room-1")
        runCurrent()
        assertTrue(repository.isChatReady())
    }

    private class FakeTransport : ChatTransport {
        private val incomingFlow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
        private val eventFlow = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 64)

        override val incoming = incomingFlow.asSharedFlow()
        override val incomingEvents = eventFlow.asSharedFlow()

        val sent = mutableListOf<Message>()
        var failNextSend = false
        var cancelNextSend = false
        var deleteEntered: CompletableDeferred<Unit>? = null
        var deleteGate: CompletableDeferred<Unit>? = null

        suspend fun deliver(message: Message) {
            incomingFlow.emit(message)
            eventFlow.emit(RoomIncomingEvent(null, message))
        }

        suspend fun deliverForRoom(roomId: String, message: Message) {
            eventFlow.emit(RoomIncomingEvent(roomId, message))
        }

        override suspend fun send(message: Message) {
            val entered = deleteEntered
            val gate = deleteGate
            if (message is ChatDelete && entered != null && gate != null) {
                entered.complete(Unit)
                gate.await()
            }
            if (cancelNextSend) {
                cancelNextSend = false
                throw kotlinx.coroutines.CancellationException("таймаут быстрого ответа")
            }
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
    fun `too long outgoing text is rejected`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        val result = repository.send("x".repeat(ChatRepository.MAX_TEXT_CHARS + 1))

        assertEquals(null, result)
        assertTrue(repository.messages.value.isEmpty())
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `too long incoming text is dropped`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "huge-text",
                text = "x".repeat(9_000),
                sentAtMillis = 1L,
            ),
        )
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
    }

    @Test
    fun `oversized peer metadata is dropped before entering history`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 1_000L })
        repository.start()
        runCurrent()

        listOf(
            ChatMessageWire(id = "reply", text = "x", sentAtMillis = 1L, replyTo = "r".repeat(129)),
            ChatMessageWire(id = "sender", text = "x", sentAtMillis = 1L, senderId = "s".repeat(129)),
            ChatMessageWire(id = "name", text = "x", sentAtMillis = 1L, senderName = "n".repeat(33)),
        ).forEach { transport.deliver(it) }
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
    }

    @Test
    fun `future peer time cannot reorder or evict messages`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 1_000L })
        repository.start()
        runCurrent()

        repeat(220) { index ->
            transport.deliver(
                ChatMessageWire(
                    id = "m$index",
                    text = "message $index",
                    sentAtMillis = if (index == 219) Long.MAX_VALUE else index.toLong(),
                    senderId = "peer",
                ),
            )
        }
        runCurrent()

        assertEquals(220, repository.messages.value.size)
        assertEquals("m0", repository.messages.value.first().id)
        assertEquals("m219", repository.messages.value.last().id)
        assertEquals(1_000L, repository.messages.value.last().sentAtMillis)
    }

    @Test
    fun `invalid outgoing photo never reaches the transport`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { false },
        )
        repository.start()
        runCurrent()

        val result = repository.sendImage("QUJD")

        assertEquals(MessageStatus.Failed, result?.status)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `too long message id is dropped`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "x".repeat(200),
                text = "ok",
                sentAtMillis = 1L,
            ),
        )
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
    }

    @Test
    fun `peer cannot edit my message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "mine" },
        )
        repository.start()
        runCurrent()

        repository.send("моё")
        transport.deliver(ChatEdit(id = "mine", text = "взлом"))
        runCurrent()

        assertEquals("моё", repository.messages.value.single().text)
    }

    @Test
    fun `peer cannot delete my message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "mine" },
        )
        repository.start()
        runCurrent()

        repository.send("моё")
        transport.deliver(ChatDelete(id = "mine"))
        runCurrent()

        assertEquals(1, repository.messages.value.size)
    }

    @Test
    fun `peer can edit and delete own message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "their",
                text = "старое",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
            ),
        )
        runCurrent()
        transport.deliver(ChatEdit(id = "their", text = "новое", senderId = "peer", senderKey = "peer-key"))
        runCurrent()
        assertEquals("новое", repository.messages.value.single().text)

        transport.deliver(ChatDelete(id = "their", senderId = "peer", senderKey = "peer-key"))
        runCurrent()
        assertTrue(repository.messages.value.isEmpty())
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

        transport.deliver(ChatMessageWire(id = "m1", text = "хай", sentAtMillis = 500L, senderId = "peer"))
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

        transport.deliver(
            ChatMessageWire(id = "m1", text = "хай", sentAtMillis = 500L, senderId = "peer", senderKey = "key-peer"),
        )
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
        transport.deliver(ChatAck(id = "mine-1", read = true, senderId = "peer", to = "local"))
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
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        val receiver = ChatRepository(
            receiverTransport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )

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
    fun `image retry repairs photo after timeout`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        val wire = ChatMessageWire(
            id = "img-retry",
            text = "",
            sentAtMillis = 1L,
            imageChunks = 3,
            senderId = "author",
            senderKey = "key-author",
        )
        transport.deliver(wire)
        runCurrent()
        assertEquals(1, repository.pendingImageCount())

        // Фото не собралось и таймаут очистил слоты.
        advanceTimeBy(121_000)
        runCurrent()
        assertEquals(0, repository.pendingImageCount())

        assertEquals(0, repository.unread.value)
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)
        repository.markRead()
        assertTrue(transport.sent.none { it is ChatAck && it.id == wire.id })

        // Повторная отправка того же сообщения должна заново создать слоты.
        transport.deliver(wire)
        runCurrent()
        assertEquals(1, repository.pendingImageCount())

        listOf("AAA", "BBB", "CCC").forEachIndexed { index, part ->
            transport.deliver(
                ChatImageChunk(
                    messageId = "img-retry",
                    index = index,
                    total = 3,
                    data = part,
                    senderId = "author",
                    senderKey = "key-author",
                ),
            )
        }
        runCurrent()

        assertEquals(1, repository.messages.value.size)
        assertEquals("AAABBBCCC", repository.messages.value.single().imageBase64)
        assertEquals(1, repository.unread.value)
        assertEquals(MessageStatus.Delivered, repository.messages.value.single().status)
    }

    @Test
    fun `absurd image chunk count is rejected without allocation`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "img-huge",
                text = "текст",
                sentAtMillis = 1L,
                imageChunks = Int.MAX_VALUE,
            ),
        )
        runCurrent()

        assertEquals(0, repository.pendingImageCount())
        assertTrue("invalid image chunk counts are rejected", repository.messages.value.isEmpty())
    }

    @Test
    fun `retryFailed resends all failed messages`() = runTest {
        val transport = FakeTransport()
        var nextId = 0
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "failed-${++nextId}" },
        )
        repository.start()
        runCurrent()

        transport.failNextSend = true
        repository.send("one")
        transport.failNextSend = true
        repository.send("two")
        assertEquals(2, repository.messages.value.count { it.status == MessageStatus.Failed })

        repository.retryFailed()

        assertEquals(0, repository.messages.value.count { it.status == MessageStatus.Failed })
        assertEquals(2, transport.sent.filterIsInstance<ChatMessageWire>().size)
    }

    @Test
    fun `retryFailed skips messages from previous sessions`() = runTest {
        val transport = FakeTransport()
        var now = 1_000L
        var nextId = 0
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { now },
            newId = { "old-${++nextId}" },
        )
        repository.start()
        runCurrent()

        // Сообщение не ушло в прошлой комнате.
        transport.failNextSend = true
        repository.send("старое")
        assertEquals(1, repository.messages.value.count { it.status == MessageStatus.Failed })

        // Новая сессия началась позже: старое сообщение досылать нельзя.
        now = 5_000L
        repository.retryFailed(sinceMillis = 5_000L)

        assertEquals(1, repository.messages.value.count { it.status == MessageStatus.Failed })
        assertTrue(transport.sent.none { it is ChatMessageWire })
    }

    @Test
    fun `retryFailed resends failures from current session only`() = runTest {
        val transport = FakeTransport()
        var now = 1_000L
        var nextId = 0
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { now },
            newId = { "msg-${++nextId}" },
        )
        repository.start()
        runCurrent()

        transport.failNextSend = true
        repository.send("старое")
        now = 5_000L
        transport.failNextSend = true
        repository.send("новое")

        repository.retryFailed(sinceMillis = 5_000L)

        val resent = transport.sent.filterIsInstance<ChatMessageWire>().map { it.text }
        assertEquals(listOf("новое"), resent)
        assertEquals(
            MessageStatus.Failed,
            repository.messages.value.first { it.text == "старое" }.status,
        )
        assertEquals(
            MessageStatus.Sent,
            repository.messages.value.first { it.text == "новое" }.status,
        )
    }

    @Test
    fun `host resends unacknowledged message when same guest returns after hosting`() = runTest {
        val transport = FakeTransport()
        var peer: String? = "guestA|keyA"
        var nextId = 0
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "queued-${++nextId}" },
            currentPeerKey = { peer },
        )
        repository.start()
        runCurrent()

        transport.failNextSend = true
        repository.send("queued for guest A")
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)
        assertEquals("guestA|keyA", repository.messages.value.single().recipientKey)

        // Хост остался один: Hosting сдвинул границу сессии вперёд.
        peer = null
        repository.retryFailed(sinceMillis = 5_000L)
        assertTrue(transport.sent.none { it is ChatMessageWire })

        // Вернулся тот же одобренный гость (тот же id и ключ подписи).
        peer = "guestA|keyA"
        repository.retryFailed(sinceMillis = 5_000L)
        assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().count { it.id == "queued-1" })
        assertEquals(MessageStatus.Sent, repository.messages.value.single().status)
    }

    @Test
    fun `host does not resend previous guests messages to new approved guest`() = runTest {
        val transport = FakeTransport()
        var peer: String? = "guestA|keyA"
        var nextId = 0
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "queued-${++nextId}" },
            currentPeerKey = { peer },
        )
        repository.start()
        runCurrent()

        transport.failNextSend = true
        repository.send("only for guest A")
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)

        // Гость A ушёл, хост одобрил другого гостя B.
        peer = "guestB|keyB"
        repository.retryFailed(sinceMillis = 5_000L)

        assertTrue(
            "message addressed to guest A must not leak to guest B",
            transport.sent.none { it is ChatMessageWire },
        )
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)
        assertEquals("guestA|keyA", repository.messages.value.single().recipientKey)
    }

    @Test
    fun `offlineQueuedMessageWithNullRecipientIsResentAfterSamePeerReconnect`() = runTest {
        val transport = FakeTransport()
        var peer: String? = null
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "offline-1" },
            currentPeerKey = { peer },
        )
        repository.start()
        runCurrent()

        transport.failNextSend = true
        val queued = repository.send("queued while offline")
        assertEquals(MessageStatus.Failed, queued?.status)
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)
        assertNull(repository.messages.value.single().recipientKey)

        peer = "host|key"
        repository.retryFailed(sinceMillis = 1_000L)
        runCurrent()

        assertEquals(
            1,
            transport.sent.filterIsInstance<ChatMessageWire>().count { it.id == "offline-1" },
        )
        assertEquals(MessageStatus.Sent, repository.messages.value.single().status)
        assertEquals("host|key", repository.messages.value.single().recipientKey)
    }

    @Test
    fun `typing is sent and remote typing expires`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 0L })
        repository.start()
        runCurrent()

        repository.notifyTyping()
        runCurrent()
        assertTrue(transport.sent.any { it is Typing && it.active })

        transport.deliver(Typing(true))
        runCurrent()
        assertTrue(repository.peerTyping.value)

        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(repository.peerTyping.value)
    }

    @Test
    fun `reply keeps quoted id`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "reply-1" },
        )
        repository.start()
        runCurrent()

        repository.send("ответ", replyTo = "original-id")

        val wire = transport.sent.filterIsInstance<ChatMessageWire>().single()
        assertEquals("original-id", wire.replyTo)
        assertEquals("original-id", repository.messages.value.single().replyTo)
    }

    @Test
    fun `own message can be edited and edit is sent`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "edit-1" },
        )
        repository.start()
        runCurrent()

        repository.send("старое")
        repository.edit("edit-1", "новое")

        assertEquals("новое", repository.messages.value.single().text)
        assertTrue(transport.sent.any { it is ChatEdit && it.text == "новое" })
    }

    @Test
    fun `deleting own message removes it everywhere`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "del-1" },
        )
        repository.start()
        runCurrent()

        repository.send("удали меня")
        repository.delete("del-1")

        assertTrue(repository.messages.value.isEmpty())
        assertTrue(transport.sent.any { it is ChatDelete && it.id == "del-1" })
    }

    @Test
    fun `incoming edit updates message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "m1",
                text = "старое",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
            ),
        )
        runCurrent()
        transport.deliver(ChatEdit(id = "m1", text = "исправлено", senderId = "peer", senderKey = "peer-key"))
        runCurrent()

        assertEquals("исправлено", repository.messages.value.single().text)
    }

    @Test
    fun `edit with different signing key cannot modify historical message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "hist",
                text = "original",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "key-original",
            ),
        )
        runCurrent()
        assertEquals("key-original", repository.messages.value.single().senderKey)

        // Тот же заявленный senderId, но другой ключ подписи текущего участника.
        // В production такой вход возможен после смены сессии: верификация идёт
        // по текущему ключу, а senderKey записи в истории не сравнивается.
        transport.deliver(
            ChatEdit(id = "hist", text = "hacked", senderId = "peer", senderKey = "key-attacker"),
        )
        runCurrent()

        assertEquals("original", repository.messages.value.single().text)
    }

    @Test
    fun `incoming delete removes message locally`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "m1",
                text = "удалится",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
            ),
        )
        runCurrent()
        transport.deliver(ChatDelete(id = "m1", senderId = "peer", senderKey = "peer-key"))
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
    }

    @Test
    fun `deleting unread incoming message decreases unread count`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "m1",
                text = "удалится",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
            ),
        )
        runCurrent()
        assertEquals(1, repository.unread.value)
        assertEquals(MessageStatus.Delivered, repository.messages.value.single().status)

        transport.deliver(ChatDelete(id = "m1", senderId = "peer", senderKey = "peer-key"))
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
        assertEquals(0, repository.unread.value)
    }

    @Test
    fun `delete with different signing key preserves historical message`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "hist",
                text = "original",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "key-original",
            ),
        )
        runCurrent()
        assertEquals(1, repository.messages.value.size)

        transport.deliver(
            ChatDelete(id = "hist", senderId = "peer", senderKey = "key-attacker"),
        )
        runCurrent()

        assertEquals("original", repository.messages.value.single().text)
    }

    @Test
    fun `failed message can be retried`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "retry-1" },
        )
        repository.start()
        runCurrent()

        transport.failNextSend = true
        repository.send("не уйдёт")
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)

        repository.retry("retry-1")

        assertEquals(MessageStatus.Sent, repository.messages.value.single().status)
        assertTrue(transport.sent.any { it is ChatMessageWire && it.id == "retry-1" })
    }

    @Test
    fun `system message cannot be deleted or edited by a peer`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(dev.trainchat.proto.SystemEvent(kind = dev.trainchat.proto.SystemEventKind.Join, actorName = "Гость"))
        runCurrent()
        val system = repository.messages.value.single()
        assertTrue(system.isSystem)

        transport.deliver(ChatDelete(id = system.id, senderId = "someone"))
        transport.deliver(ChatEdit(id = system.id, text = "подмена", senderId = "someone"))
        runCurrent()

        val after = repository.messages.value.single()
        assertEquals(system.text, after.text)
    }

    @Test
    fun `ack for a message of the peer does not change its status`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "peer-1", text = "привет", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(ChatAck(id = "peer-1", read = true))
        runCurrent()

        val message = repository.messages.value.single()
        assertEquals(MessageStatus.Delivered, message.status)
    }

    @Test
    fun `lost read receipt is resent on reconnect`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "peer-1", text = "привет", sentAtMillis = 1L, senderId = "peer"),
        )
        runCurrent()
        repository.markRead()
        runCurrent()
        assertEquals(MessageStatus.Read, repository.messages.value.single().status)
        assertEquals(
            1,
            transport.sent.filterIsInstance<ChatAck>().count { it.id == "peer-1" && it.read },
        )

        // Единственный ack потерялся: локально уже Read, обычный markRead молчит.
        repository.resendReadReceipts()
        runCurrent()

        assertEquals(
            2,
            transport.sent.filterIsInstance<ChatAck>().count { it.id == "peer-1" && it.read },
        )
    }

    @Test
    fun `duplicate wire after read replies with read ack`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        val wire = ChatMessageWire(id = "peer-1", text = "привет", sentAtMillis = 1L, senderId = "peer")
        transport.deliver(wire)
        runCurrent()
        repository.markRead()
        runCurrent()
        transport.sent.clear()

        transport.deliver(wire)
        runCurrent()

        assertEquals(1, repository.messages.value.size)
        assertEquals(
            1,
            transport.sent.filterIsInstance<ChatAck>().count { it.id == "peer-1" && it.read },
        )
    }

    @Test
    fun `repeated reaction from the same sender counts once`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "peer-2", text = "привет", sentAtMillis = 1L, senderId = "peer"),
        )
        val reaction = dev.trainchat.proto.Reaction(
            messageId = "peer-2",
            emoji = "👍",
            senderId = "peer",
            senderName = "Гость",
        )
        transport.deliver(reaction)
        transport.deliver(reaction)
        runCurrent()

        assertEquals(1, repository.messages.value.single().reactions["👍"])
    }

    @Test
    fun `repeated local reaction counts once`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "mine-1" },
        )
        repository.start()
        runCurrent()

        val sent = checkNotNull(repository.send("привет"))
        assertTrue(repository.react(sent.id, "👍"))
        repository.react(sent.id, "👍")
        runCurrent()

        assertEquals(1, repository.messages.value.single().reactions["👍"])
    }

    @Test
    fun `reaction keys are bounded with oldest evicted`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, maxTrackedIds = 4)
        repository.start()
        runCurrent()

        repeat(6) { index ->
            transport.deliver(
                ChatMessageWire(id = "m$index", text = "t$index", sentAtMillis = index.toLong()),
            )
        }
        runCurrent()
        // Флуд уникальных ключей не растит память сверх лимита.
        repeat(6) { index ->
            transport.deliver(
                dev.trainchat.proto.Reaction(
                    messageId = "m$index",
                    emoji = "👍",
                    senderId = "peer-$index",
                ),
            )
        }
        runCurrent()
        assertEquals("ключи реакций ограничены лимитом", 4, repository.trackedReactionCount())

        // Повтор той же реакции для текущего сообщения по-прежнему игнорируется.
        transport.deliver(
            dev.trainchat.proto.Reaction(messageId = "m5", emoji = "👍", senderId = "peer-5"),
        )
        runCurrent()
        assertEquals(
            "повтор реакции не накручивает счётчик",
            1,
            repository.messages.value.first { it.id == "m5" }.reactions["👍"],
        )

        // Ключ вытеснен из in-memory кэша, но сохранён в самой записи:
        // повторная доставка по-прежнему не накручивает счётчик.
        transport.deliver(
            dev.trainchat.proto.Reaction(messageId = "m0", emoji = "👍", senderId = "peer-0"),
        )
        runCurrent()
        assertEquals(
            "вытеснение кэша не приводит к повторному счёту",
            1,
            repository.messages.value.first { it.id == "m0" }.reactions["👍"],
        )
    }

    @Test
    fun `reaction with too long message id is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "m1", text = "t", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(
            dev.trainchat.proto.Reaction(
                messageId = "x".repeat(200),
                emoji = "👍",
                senderId = "peer",
            ),
        )
        runCurrent()

        assertEquals("длинный id не должен занимать бюджет", 0, repository.trackedReactionCount())
        assertTrue(repository.messages.value.single().reactions.isEmpty())
    }

    @Test
    fun `reaction with too long sender id is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "m1", text = "t", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(
            dev.trainchat.proto.Reaction(
                messageId = "m1",
                emoji = "👍",
                senderId = "p".repeat(200),
            ),
        )
        runCurrent()

        assertEquals(0, repository.trackedReactionCount())
        assertTrue(repository.messages.value.single().reactions.isEmpty())
    }

    @Test
    fun `unknown reaction id does not consume dedup budget`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        repeat(5) { index ->
            transport.deliver(
                dev.trainchat.proto.Reaction(
                    messageId = "ghost-$index",
                    emoji = "👍",
                    senderId = "peer",
                ),
            )
        }
        runCurrent()

        assertEquals(
            "реакция на неизвестный id не должна занимать слот",
            0,
            repository.trackedReactionCount(),
        )
    }

    @Test
    fun `clear resets reaction dedup`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, maxTrackedIds = 4)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(id = "m1", text = "t", sentAtMillis = 1L, senderId = "peer"),
        )
        transport.deliver(
            dev.trainchat.proto.Reaction(messageId = "m1", emoji = "👍", senderId = "peer"),
        )
        runCurrent()
        assertEquals(1, repository.trackedReactionCount())

        repository.clear()

        assertEquals("очистка истории сбрасывает и реакции", 0, repository.trackedReactionCount())
    }

    @Test
    fun `legacy message without author cannot be edited or deleted from the network`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        // Сообщение из старой истории без senderId: автора проверить нельзя.
        transport.deliver(ChatMessageWire(id = "legacy", text = "старое", sentAtMillis = 1L))
        transport.deliver(ChatEdit(id = "legacy", text = "подделка", senderId = "чужой"))
        transport.deliver(ChatDelete(id = "legacy", senderId = "чужой"))
        runCurrent()

        val message = repository.messages.value.single()
        assertEquals("текст не подделан", "старое", message.text)
    }

    @Test
    fun `react ignores unknown id and overlong emoji`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        repository.react("нет-такого", "👍")
        repository.react("m1", "abcdefghijk")
        runCurrent()

        assertTrue(
            "ничего не должно уйти в сеть",
            transport.sent.none { it is dev.trainchat.proto.Reaction },
        )
    }

    @Test
    fun `image is split into frames of the size limit`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        val base64 = "A".repeat(100_000)
        repository.sendImage(base64, caption = "подпись")

        val wire = transport.sent.filterIsInstance<ChatMessageWire>().single()
        assertEquals("100000 / 40000 = 3 кадра", 3, wire.imageChunks)

        val chunks = transport.sent.filterIsInstance<ChatImageChunk>()
        assertEquals(3, chunks.size)
        assertTrue(
            "кадр не больше лимита",
            chunks.all { it.data.length <= ChatRepository.IMAGE_CHUNK_BYTES },
        )
        assertEquals("фото собирается обратно без потерь", base64, chunks.joinToString("") { it.data })
    }

    @Test
    fun `non-ascii image payload is split by bytes not chars`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        // «Ф» — 2 байта в UTF-8: посимвольная нарезка дала бы кадр вдвое
        // больше лимита, и кадр не поместился бы в 65535 байт.
        val payload = "Ф".repeat(30_000)
        repository.sendImage(payload)

        val chunks = transport.sent.filterIsInstance<ChatImageChunk>()
        assertEquals("60_000 байт / 40_000 = 2 кадра", 2, chunks.size)
        assertTrue(
            "кадр не больше лимита в байтах",
            chunks.all { it.data.length <= ChatRepository.IMAGE_CHUNK_BYTES },
        )
        assertEquals(payload, chunks.joinToString("") { it.data })
    }

    @Test
    fun `image chunk from another sender is ignored`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "photo-1",
                text = "",
                sentAtMillis = 1L,
                senderId = "author",
                senderKey = "key-author",
                imageChunks = 1,
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "photo-1",
                index = 0,
                total = 1,
                data = "AAAA",
                senderId = "other",
                senderKey = "key-other",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "photo-1",
                index = 0,
                total = 1,
                data = "AAAA",
                senderId = "author",
                senderKey = "key-other",
            ),
        )
        runCurrent()
        assertEquals(null, repository.messages.value.single().imageBase64)

        transport.deliver(
            ChatImageChunk(
                messageId = "photo-1",
                index = 0,
                total = 1,
                data = "BBBB",
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        runCurrent()
        assertEquals("BBBB", repository.messages.value.single().imageBase64)
    }

    @Test
    fun `lost image chunk leaves message without photo`() = runTest {
        val senderTransport = FakeTransport()
        val receiverTransport = FakeTransport()
        val sender = ChatRepository(
            transport = senderTransport,
            scope = backgroundScope,
            clock = { 1L },
            newId = { "img-2" },
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        val receiver = ChatRepository(
            receiverTransport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )

        sender.start()
        receiver.start()
        runCurrent()

        sender.sendImage("A".repeat(90_000))
        runCurrent()

        // Теряем последнюю часть фото.
        val chunks = senderTransport.sent.filterIsInstance<dev.trainchat.proto.ChatImageChunk>()
        chunks.dropLast(1).forEach { receiverTransport.deliver(it) }
        senderTransport.sent.filterIsInstance<ChatMessageWire>().forEach { receiverTransport.deliver(it) }
        runCurrent()

        val message = receiver.messages.value.single()
        assertEquals(null, message.imageBase64)
    }

    @Test
    fun `typing is throttled`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 1_000L })
        repository.start()
        runCurrent()

        repository.notifyTyping()
        repository.notifyTyping()
        repository.notifyTyping()
        runCurrent()

        val typingEvents = transport.sent.filterIsInstance<Typing>().filter { it.active }
        assertEquals(1, typingEvents.size)
    }

    @Test
    fun `excess photo headers do not create orphan unread records`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        repeat(ChatRepository.MAX_PENDING_IMAGES + 2) { index ->
            transport.deliver(
                ChatMessageWire(
                    id = "photo-$index",
                    text = "",
                    sentAtMillis = 1L,
                    imageChunks = 1,
                    senderId = "author",
                    senderKey = "key-author",
                ),
            )
            runCurrent()
        }
        assertEquals(ChatRepository.MAX_PENDING_IMAGES, repository.unread.value)
        assertEquals(ChatRepository.MAX_PENDING_IMAGES, repository.messages.value.size)
        advanceTimeBy(121_000)
        runCurrent()
        assertEquals(0, repository.unread.value)
    }

    @Test
    fun `pending image times out and is dropped`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "p1",
                text = "",
                sentAtMillis = 1L,
                imageChunks = 3,
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        runCurrent()
        assertEquals(1, repository.pendingImageCount())

        advanceTimeBy(121_000)
        runCurrent()

        assertEquals(0, repository.pendingImageCount())
    }

    @Test
    fun `room message history is not automatically trimmed`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        repeat(1_200) { index ->
            transport.deliver(
                ChatMessageWire(id = "m$index", text = "сообщение $index", sentAtMillis = index.toLong()),
            )
        }
        runCurrent()

        assertEquals(1_200, repository.messages.value.size)
        assertEquals("сообщение 0", repository.messages.value.first().text)
        assertEquals("сообщение 1199", repository.messages.value.last().text)
    }

    @Test
    fun `history persistence keeps every message beyond the previous cap`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()

            repeat(240) { index ->
                transport.deliver(ChatMessageWire(id = "m$index", text = "сообщение $index", sentAtMillis = index.toLong()))
            }
            runCurrent()
            advanceTimeBy(200)
            runCurrent()

            assertEquals(240, store.rooms["room-a"]?.size)
            assertEquals("m0", store.rooms["room-a"]?.first()?.id)
            assertEquals("m239", store.rooms["room-a"]?.last()?.id)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `seen ids are bounded with oldest evicted`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, maxTrackedIds = 4)
        repository.start()
        runCurrent()

        repeat(6) { index ->
            transport.deliver(
                ChatMessageWire(id = "m$index", text = "t$index", sentAtMillis = index.toLong()),
            )
        }
        runCurrent()
        // Флуд уникальных id не растит дедуп сверх лимита.
        assertEquals("seen ограничен лимитом", 4, repository.trackedSeenIdCount())

        // Свежий id по-прежнему дедуплицируется: повтор не создаёт сообщение.
        transport.deliver(ChatMessageWire(id = "m5", text = "повтор", sentAtMillis = 6L))
        runCurrent()
        assertEquals(
            "свежий id дедуплицируется",
            1,
            repository.messages.value.count { it.id == "m5" },
        )

        // Самый старый id вытеснен, но сообщение ещё в списке: повтор
        // не должен создать вторую строку с тем же id.
        transport.deliver(ChatMessageWire(id = "m0", text = "повтор", sentAtMillis = 7L))
        runCurrent()
        assertEquals(
            "вытесненный id не создаёт дубликат",
            1,
            repository.messages.value.count { it.id == "m0" },
        )
    }

    @Test
    fun `messages stay in arrival order when peer clock is skewed`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope, clock = { 2_000L })
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "b", text = "второе", sentAtMillis = 2_000L))
        transport.deliver(ChatMessageWire(id = "a", text = "первое", sentAtMillis = 1_000L))
        runCurrent()

        assertEquals(listOf(2_000L, 1_000L), repository.messages.value.map { it.sentAtMillis })
        assertEquals(listOf("b", "a"), repository.messages.value.map { it.id })
    }

    @Test
    fun `incoming messages with equal timestamps keep arrival order`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "z", text = "first", sentAtMillis = 2_000L))
        runCurrent()
        transport.deliver(ChatMessageWire(id = "a", text = "second", sentAtMillis = 2_000L))
        runCurrent()

        assertEquals(listOf("z", "a"), repository.messages.value.map { it.id })
    }

    @Test
    fun `restored history ignores system events in unread badge`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = object : dev.trainchat.chat.MessageStore {
                override fun load(roomId: String): List<ChatMessage> = listOf(
                    ChatMessage(
                        id = "peer-1",
                        text = "привет",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer",
                    ),
                    ChatMessage(
                        id = "sys-1",
                        text = "гость присоединился",
                        sentAtMillis = 2_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        isSystem = true,
                    ),
                )

                override fun save(roomId: String, messages: List<ChatMessage>) = true
                override fun clear() = true
            }
            val repository = ChatRepository(
                transport = FakeTransport(),
                scope = backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            runCurrent()

            // messages и unread пишутся в одном блоке на Main: после runCurrent
            // оба состояния уже согласованы.
            assertEquals("системное событие не считается непрочитанным", 1, repository.unread.value)
            assertEquals(
                listOf("peer-1", "sys-1"),
                repository.messages.value.map { it.id },
            )
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    // Реальное время: блокирующий load — тестовый шов, виртуальные часы
    // не могут приостановить синхронный store.
    @Test
    fun `message sent during history load is merged not lost`() = kotlinx.coroutines.runBlocking {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        val loadStarted = java.util.concurrent.CountDownLatch(1)
        val releaseLoad = java.util.concurrent.CountDownLatch(1)
        try {
            val store = object : dev.trainchat.chat.MessageStore {
                override fun load(roomId: String): List<ChatMessage> {
                    // Загрузка «висит», пока тест не отправит сообщение:
                    // так гарантированно проверяем именно слияние, а не append.
                    loadStarted.countDown()
                    releaseLoad.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    return listOf(
                        ChatMessage(
                            id = "disk-1",
                            text = "старое",
                            sentAtMillis = 1_000L,
                            isMine = false,
                            status = MessageStatus.Delivered,
                            senderId = "peer",
                        ),
                    )
                }

                override fun save(roomId: String, messages: List<ChatMessage>) = true
                override fun clear() = true
            }
            val repository = ChatRepository(
                transport = FakeTransport(),
                scope = scope,
                store = store,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            assertTrue("загрузка истории должна начаться", loadStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
            repository.send("новое")
            // Отпускаем чтение только после отправки: порядок гарантирован.
            releaseLoad.countDown()

            kotlinx.coroutines.withTimeout(10_000) {
                while (repository.messages.value.map { it.text }.sorted() !=
                    listOf("новое", "старое")
                ) {
                    kotlinx.coroutines.delay(20)
                }
            }
            val merged = repository.messages.value
            assertEquals("дубликатов быть не должно", 2, merged.size)
            assertEquals(
                "история с диска идёт раньше нового сообщения",
                listOf("старое", "новое"),
                merged.map { it.text },
            )
            repository.close()
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `cancelled send is marked failed so it can be retried`() = runTest {
        val transport = FakeTransport()
        transport.cancelNextSend = true
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        val outcome = runCatching { repository.send("быстрый ответ") }

        assertTrue(outcome.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(
            "отменённая отправка не должна висеть в статусе Sending",
            MessageStatus.Failed,
            repository.messages.value.single().status,
        )
    }

    @Test
    fun `close flushes last message without waiting for debounce`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 60_000,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            runCurrent()
            repository.send("последнее")
            repository.close()
            runCurrent()

            assertEquals(
                listOf("последнее"),
                store.rooms["room-1"].orEmpty().map { it.text },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `flushNow persists message before debounce and is idempotent`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 60_000,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            repository.send("первое")

            repository.flushNow()
            repository.flushNow()

            assertEquals(
                listOf("первое"),
                store.rooms.getValue("room-1").map { it.text },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `flush does not write history of a room that was never activated`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            // Только switchRoom, без activateRoom: соединения не было.
            repository.switchRoom("room-1")
            repository.send("не должно сохраниться")

            repository.flushNow()

            assertTrue(
                "файл комнаты, к которой не подключились, трогать нельзя",
                store.rooms.isEmpty(),
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `clear keeps the room writable while connected`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            repository.send("до очистки")
            repository.flushNow()

            repository.clear()
            repository.send("после очистки")
            repository.flushNow()

            assertEquals(
                "после очистки при живом соединении история должна писаться дальше",
                listOf("после очистки"),
                store.rooms["room-1"].orEmpty().map { it.text },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    // Реальное время: нарезка ждёт затвор на отдельном потоке, отмена приходит
    // в конкретной точке. Виртуальный планировщик здесь не воспроизводит гонку.
    @Test
    fun `cancelled image send does not leave message stuck in sending`() = runBlocking {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        // Нарезка ждёт «затвор» на отдельном потоке: отмена приходит ровно на
        // `withContext(imageDispatcher)` — точке, которая раньше была вне try.
        val gate = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val gated = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                executor.execute {
                    gate.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    block.run()
                }
            }
        }
        try {
            val repository = ChatRepository(
                FakeTransport(),
                scope,
                imageDispatcher = gated,
                imageValidator = { true },
            )
            repository.start()
            val job = launch(kotlinx.coroutines.Dispatchers.Default) {
                repository.sendImage("A".repeat(1_000))
            }
            kotlinx.coroutines.withTimeout(5_000) {
                while (repository.messages.value.isEmpty()) kotlinx.coroutines.delay(10)
            }
            assertEquals(
                MessageStatus.Sending,
                repository.messages.value.single().status,
            )

            job.cancel()
            gate.countDown()
            job.join()

            assertEquals(
                "отмена нарезки не должна оставлять сообщение в Sending",
                MessageStatus.Failed,
                repository.messages.value.single().status,
            )
        } finally {
            gate.countDown()
            executor.shutdownNow()
            scope.coroutineContext.job.cancelAndJoin()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `clear followed by switchRoom still removes stored history`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            // История уже есть: её загрузка снимает suppressPersist, и
            // последующая запись гарантированно доходит до хранилища.
            val store = RoomMemoryStore().apply {
                rooms["room-1"] = listOf(
                    ChatMessage(
                        id = "old",
                        text = "old",
                        sentAtMillis = 1L,
                        isMine = false,
                        status = MessageStatus.Read,
                    ),
                )
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-1")
            repository.activateRoom()
            runCurrent()
            repository.send("старое")
            repository.flushNow()
            assertTrue(store.rooms["room-1"].orEmpty().any { it.text == "старое" })

            // Очистка идёт через общий планировщик: switchRoom ждёт
            // storeClearJob, поэтому поздняя запись не воскрешает файл.
            repository.clear()
            repository.switchRoom("room-2")

            assertTrue(
                "очистка не должна теряться при смене комнаты",
                store.rooms.isEmpty(),
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class RoomMemoryStore : dev.trainchat.chat.MessageStore {
        val rooms = mutableMapOf<String, List<ChatMessage>>()

        override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            rooms[roomId] = messages
            return true
        }

        override fun clear(): Boolean {
            rooms.clear()
            return true
        }
    }

    @Test
    fun `history of another room is not shown and not acknowledged`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore().apply {
                rooms["room-a"] = listOf(
                    ChatMessage(
                        id = "a-1",
                        text = "из комнаты A",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer-a",
                    ),
                )
            }
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()

            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals("история комнаты A загружена", 1, repository.unread.value)

            repository.switchRoom("room-b")
            repository.activateRoom()
            runCurrent()
            assertEquals(
                "история комнаты A не видна в комнате B",
                emptyList<ChatMessage>(),
                repository.messages.value,
            )

            transport.sent.clear()
            repository.markRead()
            runCurrent()

            assertEquals(0, repository.unread.value)
            assertTrue(
                "сообщения комнаты A не подтверждаются в комнате B: ${transport.sent}",
                transport.sent.none { it is ChatAck && it.id == "a-1" },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `mark read acknowledges only messages received in this session`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore().apply {
                rooms["room"] = listOf(
                    ChatMessage(
                        id = "history",
                        text = "из прошлого раза",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer",
                    ),
                )
            }
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()

            repository.switchRoom("room")
            repository.activateRoom()
            runCurrent()

            // Пришло уже в этой сессии, но с «часами» отправителя в прошлом.
            transport.deliver(
                ChatMessageWire(
                    id = "live",
                    text = "сейчас",
                    sentAtMillis = 1L,
                    senderId = "peer",
                    senderKey = "key-peer",
                ),
            )
            runCurrent()

            repository.markRead()
            runCurrent()

            assertEquals(
                "локально прочитано всё, что видно",
                setOf(MessageStatus.Read),
                repository.messages.value.map { it.status }.toSet(),
            )
            assertTrue(
                "подтверждение полученного в этой сессии ушло",
                transport.sent.any { it is ChatAck && it.id == "live" && it.read },
            )
            assertTrue(
                "загруженная история не подтверждается: ${transport.sent}",
                transport.sent.none { it is ChatAck && it.id == "history" && it.read },
            )
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `foreign photo header cannot hijack pending image`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "p1",
                text = "",
                sentAtMillis = 1L,
                imageChunks = 2,
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        // Чужой заголовок с тем же id и один чанк от него.
        transport.deliver(
            ChatMessageWire(
                id = "p1",
                text = "",
                sentAtMillis = 2L,
                imageChunks = 1,
                senderId = "other",
                senderKey = "key-other",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "p1",
                index = 0,
                total = 1,
                data = "ZZZZ",
                senderId = "other",
                senderKey = "key-other",
            ),
        )
        runCurrent()
        assertEquals(null, repository.messages.value.single().imageBase64)

        // Настоящий автор всё ещё может собрать своё фото.
        transport.deliver(
            ChatImageChunk(
                messageId = "p1",
                index = 0,
                total = 2,
                data = "AAAA",
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "p1",
                index = 1,
                total = 2,
                data = "BBBB",
                senderId = "author",
                senderKey = "key-author",
            ),
        )
        runCurrent()
        assertEquals("AAAABBBB", repository.messages.value.single().imageBase64)
    }

    @Test
    fun `same author with another key cannot restart pending image`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "p2",
                text = "",
                sentAtMillis = 1L,
                imageChunks = 2,
                senderId = "author",
                senderKey = "key-a",
            ),
        )
        transport.deliver(
            ChatMessageWire(
                id = "p2",
                text = "",
                sentAtMillis = 2L,
                imageChunks = 1,
                senderId = "author",
                senderKey = "key-b",
            ),
        )
        transport.deliver(
            ChatImageChunk(
                messageId = "p2",
                index = 0,
                total = 1,
                data = "ZZZZ",
                senderId = "author",
                senderKey = "key-b",
            ),
        )
        runCurrent()

        assertEquals(null, repository.messages.value.single().imageBase64)
    }

    @Test
    fun `ack addressed to another author is ignored and read is not downgraded`() = runTest {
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

        transport.deliver(ChatAck(id = "mine-1", read = true, senderId = "peer", to = "other"))
        runCurrent()
        assertEquals(MessageStatus.Sent, repository.messages.value.single().status)

        transport.deliver(ChatAck(id = "mine-1", read = true, senderId = "peer", to = "local"))
        runCurrent()
        assertEquals(MessageStatus.Read, repository.messages.value.single().status)

        transport.deliver(ChatAck(id = "mine-1", read = false, senderId = "peer", to = "local"))
        runCurrent()
        assertEquals(MessageStatus.Read, repository.messages.value.single().status)
    }

    private fun storedMessage(id: String, text: String = id) = ChatMessage(
        id = id,
        text = text,
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )

    @Test
    fun `switching rooms does not overwrite previous history`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SingleFileStore().apply {
                roomId = "room-a"
                messages = listOf(storedMessage("a-1"))
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(listOf("a-1"), repository.messages.value.map { it.id })

            repository.switchRoom("foreign-room")
            assertEquals("room-a", store.roomId)
            assertEquals(listOf("a-1"), store.messages.map { it.id })

            repository.switchRoom("room-b")
            repository.activateRoom()
            runCurrent()
            assertEquals(2, store.loadCalls)
            advanceTimeBy(600)
            runCurrent()

            assertEquals("история room-a осталась на диске", "room-a", store.roomId)
            assertEquals(listOf("a-1"), store.messages.map { it.id })
            assertEquals("пустой снапшот не должен был записаться", 0, store.emptySaves)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `last message before switch is persisted to old room`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = RoomMemoryStore().apply {
                rooms["room-a"] = listOf(storedMessage("a-1"))
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()

            // debounce 3 с заведомо не успел: сообщение уходит сразу.
            repository.send("последнее")
            repository.switchRoom("room-b")

            val saved = store.rooms["room-a"].orEmpty().map { it.id }
            assertTrue("старая история на месте", "a-1" in saved)
            assertTrue(
                "последнее сообщение старой комнаты не потеряно: $saved",
                saved.any { it != "a-1" },
            )
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class BlockingSaveStore : dev.trainchat.chat.MessageStore {
        val rooms = mutableMapOf<String, List<ChatMessage>>()
        val firstSaveStarted = java.util.concurrent.CountDownLatch(1)
        val releaseFirstSave = java.util.concurrent.CountDownLatch(1)
        private val saves = java.util.concurrent.atomic.AtomicInteger()

        override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (saves.incrementAndGet() == 1) {
                firstSaveStarted.countDown()
                releaseFirstSave.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            rooms[roomId] = messages
            return true
        }

        override fun clear(): Boolean {
            rooms.clear()
            return true
        }
    }

    // Реальное время: блокирующий save — тестовый шов, чтобы поймать
    // сообщение ровно между снапшотом и записью.
    @Test
    fun `message arriving during save is written to old room too`() = kotlinx.coroutines.runBlocking {
        kotlinx.coroutines.Dispatchers.setMain(kotlinx.coroutines.Dispatchers.Default)
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        try {
            val store = BlockingSaveStore().apply {
                rooms["room-a"] = listOf(storedMessage("a-1"))
            }
            val transport = FakeTransport()
            val repository = ChatRepository(transport, scope, store = store)
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            kotlinx.coroutines.withTimeout(10_000) {
                while (repository.messages.value.none { it.id == "a-1" }) {
                    kotlinx.coroutines.delay(20)
                }
            }

            repository.send("перед сменой")
            val switching = scope.launch(
                kotlinx.coroutines.Dispatchers.Default,
            ) { repository.switchRoom("room-b") }
            assertTrue(
                "первая запись началась",
                store.firstSaveStarted.await(10, java.util.concurrent.TimeUnit.SECONDS),
            )

            // Сообщение приходит, пока снапшот уже пишется.
            transport.deliver(
                ChatMessageWire(id = "during", text = "во время", sentAtMillis = 2L),
            )
            kotlinx.coroutines.withTimeout(10_000) {
                while (repository.messages.value.none { it.id == "during" }) {
                    kotlinx.coroutines.delay(10)
                }
            }
            store.releaseFirstSave.countDown()
            switching.join()

            val saved = store.rooms["room-a"].orEmpty()
            assertTrue(
                "пришедшее во время записи сообщение потеряно: ${saved.map { it.id }}",
                saved.any { it.id == "during" },
            )
            assertTrue(
                "отправленное перед сменой сообщение потеряно: ${saved.map { it.id }}",
                saved.any { it.isMine && it.text == "перед сменой" },
            )
            repository.close()
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `switching room while connected loads its history`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = SingleFileStore().apply {
                roomId = "room-a"
                messages = listOf(storedMessage("a-1"))
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()

            // Второй коллектор AppGraph может не прислать Connected повторно:
            // switchRoom обязан сам прочитать историю уже подключённой комнаты.
            repository.switchRoom("room-a")
            runCurrent()

            assertEquals(listOf("a-1"), repository.messages.value.map { it.id })
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `empty history outcome does not block saving`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            // Файла нет: Empty, а не Error. Запись должна остаться разрешённой.
            val store = SingleFileStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(1, store.loadCalls)

            repository.send("новое")
            advanceTimeBy(200)
            runCurrent()

            assertEquals("Empty не должен запрещать запись", "room-a", store.roomId)
            assertEquals(1, store.messages.size)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `deleting all messages persists empty history`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = SingleFileStore()
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(1, store.loadCalls)

            repository.send("последнее")
            advanceTimeBy(ChatRepository.PERSIST_DEBOUNCE_MS + 100)
            runCurrent()
            assertEquals("сообщение должно сохраниться", 1, store.messages.size)

            // Удаляем всё по одному: debounce получит пустой снапшот.
            // Файл принадлежит комнате (Loaded), поэтому пустота —
            // результат удалений, а не очистка состояния при
            // переключении: её надо записать, иначе после рестарта
            // удалённые сообщения «воскреснут».
            val emptyBefore = store.emptySaves
            repository.delete(repository.messages.value.single().id)
            advanceTimeBy(ChatRepository.PERSIST_DEBOUNCE_MS + 100)
            runCurrent()

            assertEquals(
                "удаление последнего сообщения должно записать пустую историю",
                emptyList<ChatMessage>(),
                store.messages,
            )
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `legacy keyless message cannot be edited or deleted by a forged sender`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(ChatMessageWire(id = "legacy", text = "old", sentAtMillis = 1L, senderId = "old-peer"))
        runCurrent()
        // A different signing key cannot claim authorship of a keyless legacy row.
        transport.deliver(ChatEdit(id = "legacy", text = "hacked", senderId = "old-peer", senderKey = "attacker"))
        transport.deliver(ChatDelete(id = "legacy", senderId = "old-peer", senderKey = "attacker"))
        runCurrent()

        assertEquals("old", repository.messages.value.single().text)
    }

    @Test
    fun `manual retry does not forward a message to a replacement peer`() = runTest {
        val transport = FakeTransport()
        var peer = "A|key-a"
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "secret-1" },
            currentPeerKey = { peer },
        )
        repository.start()
        runCurrent()
        transport.failNextSend = true
        repository.send("for A")
        assertEquals("A|key-a", repository.messages.value.single().recipientKey)

        peer = "B|key-b"
        assertFalse(repository.retry("secret-1"))
        assertTrue(transport.sent.none { it is ChatMessageWire })

        peer = "A|key-a"
        assertTrue(repository.retry("secret-1"))
        assertTrue(transport.sent.any { it is ChatMessageWire && it.id == "secret-1" })
    }

    @Test
    fun `photo header with both inline and chunked image is rejected`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()

        transport.deliver(
            ChatMessageWire(
                id = "both",
                text = "caption",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
                imageBase64 = "QUJD",
                imageChunks = 1,
            ),
        )
        runCurrent()

        assertTrue(repository.messages.value.isEmpty())
        assertEquals(0, repository.pendingImageCount())
    }

    @Test
    fun `reaction keys per message are bounded`() = runTest {
        val transport = FakeTransport()
        val repository = ChatRepository(transport, backgroundScope)
        repository.start()
        runCurrent()
        transport.deliver(
            ChatMessageWire(
                id = "m1",
                text = "text",
                sentAtMillis = 1L,
                senderId = "peer",
                senderKey = "peer-key",
            ),
        )
        runCurrent()

        repeat(80) { index ->
            transport.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "user-$index"))
        }
        runCurrent()

        val message = repository.messages.value.single()
        assertEquals(ChatRepository.MAX_REACTION_KEYS, message.reactionKeys.size)
        assertEquals(ChatRepository.MAX_REACTION_KEYS, message.reactions["👍"])
    }

    @Test
    fun `history read error never overwrites the file`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            var saves = 0
            val store = object : dev.trainchat.chat.MessageStore {
                override fun load(roomId: String): List<ChatMessage> = emptyList()
                override fun loadOutcome(roomId: String) = dev.trainchat.chat.HistoryLoad.Error
                override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
                    saves++
                    return true
                }
                override fun clear() = true
            }
            val repository = ChatRepository(
                FakeTransport(),
                backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            repository.send("новое")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)
            advanceTimeBy(600)
            runCurrent()
            assertEquals("битый файл не перезаписывается", 0, saves)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `read error keeps accepted outgoing and incoming messages after room switch and reopen`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            val original = ChatMessage(
                id = "original-a",
                text = "старое",
                sentAtMillis = 1_000L,
                isMine = false,
                status = MessageStatus.Delivered,
                senderId = "peer",
            )
            store.seed("room-a", listOf(original))
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            var nextId = 0
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 2_000L + nextId },
                newId = { "new-${++nextId}" },
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            val outgoing = checkNotNull(repository.send("новое исходящее"))
            assertEquals(MessageStatus.Sent, outgoing.status)
            assertTrue(transport.sent.any { it is ChatMessageWire && it.text == "новое исходящее" })
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-1",
                    text = "новое входящее",
                    sentAtMillis = 2_500L,
                    senderId = "peer",
                ),
            )
            runCurrent()
            assertTrue(
                "входящее подтверждается только после устойчивой записи",
                transport.sent.any { it is ChatAck && it.id == "incoming-1" },
            )

            repository.switchRoom("room-b")
            runCurrent()
            repository.switchRoom("room-a")
            store.failingRooms -= "room-a"
            repository.activateRoom()
            runCurrent()
            val reopenedIds = repository.messages.value.map { it.id }
            assertEquals(listOf("original-a", "new-1", "incoming-1"), reopenedIds)

            // Свежий экземпляр над тем же хранилищем видит то же состояние.
            val freshTransport = FakeTransport()
            val fresh = ChatRepository(
                transport = freshTransport,
                scope = backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            fresh.start()
            fresh.switchRoom("room-a")
            fresh.activateRoom()
            runCurrent()
            assertEquals(
                listOf("original-a", "new-1", "incoming-1"),
                fresh.messages.value.map { it.id },
            )
            assertEquals(
                "новое входящее",
                fresh.messages.value.first { it.id == "incoming-1" }.text,
            )
            repository.close()
            fresh.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `failed pending write rejects outgoing and incoming and keeps original history`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            val original = ChatMessage(
                id = "original-a",
                text = "старое",
                sentAtMillis = 1_000L,
                isMine = false,
                status = MessageStatus.Delivered,
                senderId = "peer",
            )
            store.seed("room-a", listOf(original))
            store.failingRooms += "room-a"
            store.failPendingWrites = true
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            assertNull(repository.send("не принято"))
            assertTrue(transport.sent.isEmpty())
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-rejected",
                    text = "входящее не принято",
                    sentAtMillis = 2_000L,
                    senderId = "peer",
                ),
            )
            runCurrent()
            assertTrue("входящее без устойчивой записи не подтверждается", transport.sent.isEmpty())
            assertTrue(repository.messages.value.isEmpty())
            assertEquals(listOf(original), store.rooms["room-a"])
            assertEquals(0, store.baseSaves)

            store.failPendingWrites = false
            assertNotNull(repository.send("принято позже"))
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-retried",
                    text = "входящее принято",
                    sentAtMillis = 2_100L,
                    senderId = "peer",
                ),
            )
            runCurrent()
            assertTrue(transport.sent.any { it is ChatAck && it.id == "incoming-retried" })
            assertEquals(listOf(original), store.rooms["room-a"])
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending merge preserves edits reactions and is idempotent across retries`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.seed(
                "room-a",
                listOf(
                    ChatMessage(
                        id = "original-a",
                        text = "старое",
                        sentAtMillis = 1_000L,
                        isMine = false,
                        status = MessageStatus.Delivered,
                        senderId = "peer",
                    ),
                ),
            )
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 3_000L },
                newId = { "pending-1" },
                store = store,
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            val sent = checkNotNull(repository.send("черновик"))
            assertTrue(repository.edit(sent.id, "исправлено"))
            assertTrue(repository.react(sent.id, "👍"))
            repository.switchRoom("room-b")
            runCurrent()
            store.failingRooms -= "room-a"
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            val merged = repository.messages.value
            assertEquals(listOf("original-a", "pending-1"), merged.map { it.id })
            assertEquals("исправлено", merged[1].text)
            assertEquals(mapOf("👍" to 1), merged[1].reactions)
            assertEquals(1, store.baseSaves)
            assertTrue(store.pending["room-a"].isNullOrEmpty())

            // Повторное открытие не меняет результат и не дублирует строки.
            repository.switchRoom("room-b")
            runCurrent()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(listOf("original-a", "pending-1"), repository.messages.value.map { it.id })
            assertEquals("исправлено", repository.messages.value[1].text)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `failedReactionRollbackInPendingModeLeavesNoGhostReaction`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.failingRooms += "room-a"
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            transport.deliver(
                ChatMessageWire(id = "msg-1", text = "привет", sentAtMillis = 2_000L, senderId = "peer"),
            )
            runCurrent()
            assertTrue(repository.messages.value.single { it.id == "msg-1" }.reactions.isEmpty())

            transport.failNextSend = true
            assertFalse(repository.react("msg-1", "👍"))
            val afterRollback = repository.messages.value.single { it.id == "msg-1" }
            assertTrue(afterRollback.reactions.isEmpty())
            assertTrue(afterRollback.reactionKeys.isEmpty())
            val pendingAfterRollback = store.loadPendingChanges("room-a")
                ?.messages
                ?.singleOrNull { it.id == "msg-1" }
            assertNotNull(pendingAfterRollback)
            assertTrue(pendingAfterRollback!!.reactions.isEmpty())
            assertTrue(pendingAfterRollback.reactionKeys.isEmpty())

            repository.switchRoom("room-b")
            runCurrent()
            store.failingRooms -= "room-a"
            repository.switchRoom("room-a")
            runCurrent()

            val reopened = repository.messages.value.single { it.id == "msg-1" }
            assertTrue(reopened.reactions.isEmpty())
            assertTrue(reopened.reactionKeys.isEmpty())
            assertTrue(store.pending["room-a"].orEmpty().isEmpty())

            transport.failNextSend = false
            assertTrue(repository.react("msg-1", "👍"))
            assertEquals(1, transport.sent.filterIsInstance<Reaction>().size)
            assertEquals(mapOf("👍" to 1), repository.messages.value.single { it.id == "msg-1" }.reactions)
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    @Test
    fun `delete own message during room switch commits to original snapshot room`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val store = SwitchableRoomStore()
            store.seed(
                "room-a",
                listOf(
                    ChatMessage(
                        id = "mine-1",
                        text = "delete me",
                        sentAtMillis = 1_000L,
                        isMine = true,
                        status = MessageStatus.Sent,
                        senderId = "local",
                    ),
                ),
            )
            val transport = FakeTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                persistDebounceMs = 100,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(listOf("mine-1"), repository.messages.value.map { it.id })

            val entered = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            transport.deleteEntered = entered
            transport.deleteGate = gate
            val deleting = async { repository.delete("mine-1") }
            runCurrent()
            assertTrue(entered.isCompleted)

            repository.switchRoom("room-b")
            runCurrent()
            assertEquals("room-b", repository.historyRoom.value)
            gate.complete(Unit)
            runCurrent()

            assertTrue(deleting.await())
            assertTrue(store.rooms["room-a"].orEmpty().none { it.id == "mine-1" })
            assertTrue(repository.messages.value.isEmpty())
            repository.close()
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }
    }

    private class SwitchableRoomStore : dev.trainchat.chat.MessageStore {
        val rooms = mutableMapOf<String, List<ChatMessage>>()
        val pending = mutableMapOf<String, List<ChatMessage>>()
        val failingRooms = mutableSetOf<String>()
        var failPendingWrites = false
        var baseSaves = 0

        fun seed(room: String, messages: List<ChatMessage>) {
            rooms[room] = messages
        }

        override fun load(roomId: String): List<ChatMessage> = loadOutcome(roomId).let {
            (it as? dev.trainchat.chat.HistoryLoad.Loaded)?.messages.orEmpty()
        }

        override fun loadOutcome(roomId: String): dev.trainchat.chat.HistoryLoad {
            if (roomId in failingRooms) return dev.trainchat.chat.HistoryLoad.Error
            val messages = rooms[roomId].orEmpty()
            return if (messages.isEmpty()) dev.trainchat.chat.HistoryLoad.Empty else dev.trainchat.chat.HistoryLoad.Loaded(messages)
        }

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (roomId in failingRooms) return false
            baseSaves++
            rooms[roomId] = messages
            return true
        }

        override fun loadPending(roomId: String): List<ChatMessage>? = pending[roomId].orEmpty()

        override fun savePending(roomId: String, messages: List<ChatMessage>): Boolean {
            if (failPendingWrites) return false
            pending[roomId] = messages
            return true
        }

        override fun clearPending(roomId: String): Boolean {
            pending.remove(roomId)
            return true
        }

        override fun clear(): Boolean {
            rooms.clear()
            pending.clear()
            return true
        }
    }

    /** Имитация одного history.enc: файл принадлежит только одной комнате. */
    private class SingleFileStore : dev.trainchat.chat.MessageStore {
        @Volatile var roomId: String? = null

        @Volatile var messages: List<ChatMessage> = emptyList()

        @Volatile var emptySaves = 0

        @Volatile var loadCalls = 0

        override fun load(roomId: String): List<ChatMessage> = if (this.roomId == roomId) messages else emptyList()

        override fun loadOutcome(roomId: String): dev.trainchat.chat.HistoryLoad {
            loadCalls++
            return if (this.roomId == roomId) {
                dev.trainchat.chat.HistoryLoad.Loaded(messages)
            } else {
                dev.trainchat.chat.HistoryLoad.Empty
            }
        }

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            this.roomId = roomId
            this.messages = messages
            // счётчик — последним, чтобы poll по нему не прочитал старый список
            if (messages.isEmpty()) emptySaves++
            return true
        }

        override fun clear(): Boolean {
            roomId = null
            messages = emptyList()
            return true
        }
    }
}
