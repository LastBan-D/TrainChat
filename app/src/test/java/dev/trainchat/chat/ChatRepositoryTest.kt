package dev.trainchat.chat

import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Typing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatRepositoryTest {

    @Before
    fun installMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun restoreMain() {
        Dispatchers.resetMain()
    }

    @Test
    fun `invalid photo metadata and wrong room do not create an outgoing record`() = runTest {
        val transport = FakeTransport()
        var room = "room"
        val chat = ChatRepository(transport, backgroundScope, expectedRoom = { room })
        chat.start()
        chat.switchRoom(room)
        runCurrent()
        assertNull(chat.sendImage("QUJD", caption = "x".repeat(4097)))
        assertNull(chat.sendImage("QUJD", replyTo = " "))
        assertNull(chat.send("text", replyTo = " "))
        room = "other"
        assertNull(chat.sendImage("QUJD"))
        assertFalse(chat.edit("missing", "new"))
        assertTrue(chat.messages.value.isEmpty())
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `paired transport never broadcasts offline text photos or edits without an owner`() = runTest {
        val transport = SwitchableTransport(backgroundScope, pairedRoom = true)
        val chat = ChatRepository(
            transport,
            backgroundScope,
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
        )
        chat.start()
        chat.switchRoom("room")
        runCurrent()
        val text = checkNotNull(chat.send("private"))
        assertEquals(MessageStatus.Failed, text.status)
        assertFalse(chat.edit(text.id, "new"))
        assertEquals(MessageStatus.Failed, chat.sendImage("QUJD")?.status)
        assertEquals("private", chat.messages.value.first().text)
    }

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
    fun `new room recovers while old scan waits for a peer`() = runTest {
        val transport = FakeTransport()
        var owner = "a|key"
        val chat = ChatRepository(transport, backgroundScope, currentPeerKey = { owner })
        chat.start()
        chat.switchRoom("a")
        runCurrent()
        transport.failNextSend = true
        chat.send("A")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        transport.sendGate = gate
        val old = async { chat.retryFailed() }
        runCurrent()
        assertFalse(old.isCompleted)
        owner = "b|key"
        chat.switchRoom("b")
        runCurrent()
        transport.sendGate = null
        transport.failNextSend = true
        chat.send("B")
        chat.retryFailed()
        assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().count { it.text == "B" })
        gate.complete(Unit)
        old.await()
        assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().count { it.text == "B" })
    }

    @Test
    fun `unrelated colliding message IDs do not serialize text behind photo`() = runTest {
        val transport = FakeTransport()
        val ids = ArrayDeque(listOf("Aa", "BB"))
        assertEquals("Aa".hashCode(), "BB".hashCode())
        val chat = ChatRepository(
            transport,
            backgroundScope,
            newId = { ids.removeFirst() },
            currentPeerKey = { "peer|key" },
            imageValidator = { true },
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        chat.start()
        chat.switchRoom("room")
        runCurrent()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        transport.sendGate = gate
        val photo = async { chat.sendImage("AAAA") }
        runCurrent()
        assertFalse(photo.isCompleted)
        transport.sendGate = null
        val text = async { chat.send("text while photo is blocked") }
        runCurrent()
        assertTrue("unrelated text must not wait for a photo hash collision", text.isCompleted)
        assertEquals(MessageStatus.Sent, text.await()?.status)
        gate.complete(Unit)
        assertEquals(MessageStatus.Sent, photo.await()?.status)
    }

    @Test
    fun `leaving the editor does not cancel a photo already being sent`() = runTest {
        val transport = FakeTransport()
        val chat = ChatRepository(
            transport,
            backgroundScope,
            currentPeerKey = { "peer|key" },
            imageValidator = { true },
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        chat.start()
        chat.switchRoom("room")
        runCurrent()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        transport.sendGate = gate
        val editor = async { chat.sendImageFromEditor("AAAA", "photo", null) }
        runCurrent()
        assertEquals(MessageStatus.Sending, chat.messages.value.single().status)
        editor.cancelAndJoin()
        assertEquals(MessageStatus.Sending, chat.messages.value.single().status)
        gate.complete(Unit)
        runCurrent()
        assertEquals(MessageStatus.Sent, chat.messages.value.single().status)
        assertEquals(1, transport.sent.filterIsInstance<ChatMessageWire>().size)
        assertEquals(1, transport.sent.filterIsInstance<ChatImageChunk>().size)
    }

    @Test
    fun `editor photo admission is bounded and repository close cancels accepted transfers`() = runTest {
        val transport = FakeTransport()
        val chat = ChatRepository(
            transport,
            backgroundScope,
            currentPeerKey = { "peer|key" },
            imageValidator = { true },
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        chat.start()
        chat.switchRoom("room")
        runCurrent()
        transport.sendGate = kotlinx.coroutines.CompletableDeferred()
        val first = async { chat.sendImageFromEditor("AAAA", "first", null) }
        val second = async { chat.sendImageFromEditor("AAAA", "second", null) }
        runCurrent()
        assertEquals(2, chat.messages.value.size)
        assertNull(chat.sendImageFromEditor("AAAA", "excess", null))
        assertEquals(2, chat.messages.value.size)
        chat.close()
        runCurrent()
        assertTrue(first.isCancelled)
        assertTrue(second.isCancelled)
        assertNull(chat.sendImageFromEditor("AAAA", "closed", null))
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun `a replacement peer receives no text edits or photo chunks during a delayed send`() = runTest {
        val transport = FakeTransport()
        var owner = "a|key"
        val chat = ChatRepository(
            transport,
            backgroundScope,
            currentPeerKey = { owner },
            imageValidator = { true },
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        chat.start()
        chat.switchRoom("room")
        runCurrent()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        transport.sendGate = gate
        val text = async { chat.send("private") }
        val image = async { chat.sendImage("A".repeat(90_000)) }
        runCurrent()
        assertFalse(text.isCompleted)
        assertFalse(image.isCompleted)
        owner = "b|key"
        gate.complete(Unit)
        val sent = checkNotNull(text.await())
        assertNotNull(image.await())
        chat.edit(sent.id, "updated")
        assertTrue(transport.sent.size >= 4)
        assertEquals(transport.sent.size, transport.targets.size)
        assertEquals(setOf("a|key"), transport.targets.toSet())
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
        val store = PagedMemoryStore()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            store = store,
            clock = { 1L },
            newId = { "del-1" },
            storageDispatcher = UnconfinedTestDispatcher(testScheduler),
            isConnected = { true },
            currentPeerKey = { "guest|peer-key" },
        )
        repository.start()
        runCurrent()

        repository.switchRoom("delete-room")
        repository.send("удали меня")
        assertTrue(repository.delete("del-1"))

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
}
