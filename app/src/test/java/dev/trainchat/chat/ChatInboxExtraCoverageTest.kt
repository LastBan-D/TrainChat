package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Typing
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Targets remaining duplicate, ack, author-binding and typing guards in [ChatInbox]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatInboxExtraCoverageTest {

    private inner class Harness(val testScope: TestScope) {
        val events = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 256)
        val sent = mutableListOf<Message>()
        val host = FakeHost().apply { session = ChatSessionSnapshot("room-a", 1) }

        val transport = object : RoomTransport {
            override val incomingEvents: Flow<RoomIncomingEvent> = events.asSharedFlow()
            override val incoming: Flow<Message> = incomingEvents.map { it.message }
            override suspend fun send(message: Message) {
                sent += message
            }
        }

        val inbox = ChatInbox(
            scope = testScope.backgroundScope,
            transport = transport,
            clock = { 1_000L },
            newId = { "sys-1" },
            localId = "me",
            maxTrackedIds = 32,
            imageDispatcher = UnconfinedTestDispatcher(testScope.testScheduler),
            imageValidator = { true },
            isReady = { true },
            host = host,
            signAck = { it },
            systemText = ChatInbox::defaultSystemText,
        )

        fun start() {
            inbox.start()
            testScope.runCurrent()
        }

        suspend fun deliver(message: Message) {
            events.emit(RoomIncomingEvent(null, message))
            testScope.runCurrent()
        }
    }

    private inner class FakeHost : ChatInbox.Host {
        var session: ChatSessionSnapshot? = null
        val records = mutableListOf<ChatMessage>()
        val appended = mutableListOf<ChatMessage>()
        val statusUpdates = mutableListOf<Pair<String, MessageStatus>>()
        val textEdits = mutableListOf<Pair<String, String>>()
        val removed = mutableListOf<String>()
        val typing = mutableListOf<Boolean>()

        override val messages: List<ChatMessage> get() = records
        override fun captureSession(): ChatSessionSnapshot? = session
        override fun isCurrentSession(session: ChatSessionSnapshot): Boolean = session == this@FakeHost.session
        override suspend fun findMessage(session: ChatSessionSnapshot, id: String): ChatMessage? = records.firstOrNull { it.id == id }
        override suspend fun append(session: ChatSessionSnapshot, message: ChatMessage): Boolean {
            records += message
            appended += message
            return true
        }
        override suspend fun updateStatus(session: ChatSessionSnapshot, id: String, status: MessageStatus): Boolean {
            statusUpdates += id to status
            return true
        }
        override suspend fun editText(session: ChatSessionSnapshot, id: String, text: String): Boolean {
            textEdits += id to text
            return true
        }
        override suspend fun addReaction(session: ChatSessionSnapshot, messageId: String, emoji: String, key: String): Boolean = true
        override suspend fun removeMessage(session: ChatSessionSnapshot, id: String): Boolean {
            removed += id
            return true
        }
        override fun setUnread(session: ChatSessionSnapshot, count: Int) = Unit
        override fun incrementUnread(session: ChatSessionSnapshot) = Unit
        override fun setPeerTyping(session: ChatSessionSnapshot, active: Boolean) {
            typing += active
        }
        override suspend fun replaceImage(session: ChatSessionSnapshot, messageId: String, base64: String): Boolean = true

        fun seed(message: ChatMessage) {
            records += message
        }
    }

    private fun peer(
        id: String = "m1",
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = "peer",
        senderKey: String? = "peer-key",
        imageBase64: String? = null,
        imagePending: Boolean = false,
        isMine: Boolean = false,
    ) = ChatMessage(
        id = id,
        text = "hello",
        sentAtMillis = 1_000L,
        isMine = isMine,
        status = status,
        senderId = senderId,
        senderKey = senderKey,
        imageBase64 = imageBase64,
        imagePending = imagePending,
    )

    private fun wire(
        id: String = "m1",
        senderId: String? = "peer",
        senderKey: String? = "peer-key",
        imageChunks: Int? = null,
    ) = ChatMessageWire(
        id = id,
        text = "hello",
        sentAtMillis = 1_000L,
        senderId = senderId,
        senderKey = senderKey,
        imageChunks = imageChunks,
    )

    @Test
    fun `seen id with no matching message is ignored without ack`() = runTest {
        val h = Harness(this).apply { start() }
        h.inbox.rememberAll(listOf("ghost"))

        h.deliver(wire("ghost"))

        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `duplicate retry with null or mismatched sender id is ignored`() = runTest {
        val h = Harness(this).apply { start() }
        h.host.seed(peer())
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(wire(senderId = null))
        h.deliver(wire(senderId = " "))
        h.deliver(wire(senderId = "other"))

        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.host.records.size)
    }

    @Test
    fun `duplicate chunked header for completed unread photo replies with delivered ack`() = runTest {
        val h = Harness(this).apply { start() }
        h.host.seed(peer(imageBase64 = "AAAA", status = MessageStatus.Delivered))
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(wire(imageChunks = 1))

        val ack = h.sent.filterIsInstance<ChatAck>().single()
        assertEquals(false, ack.read)
        assertEquals(0, h.inbox.pendingImageCount())
    }

    @Test
    fun `repeated read ack on an already read own message keeps read status`() = runTest {
        val h = Harness(this).apply { start() }
        h.host.seed(peer(isMine = true, status = MessageStatus.Read))

        h.deliver(ChatAck(id = "m1", senderId = "peer", to = "me", read = true))
        h.deliver(ChatAck(id = "m1", senderId = "peer", to = "me", read = false))

        assertEquals(listOf("m1" to MessageStatus.Read), h.host.statusUpdates)
    }

    @Test
    fun `edit and delete require exact stored sender key`() = runTest {
        val h = Harness(this).apply { start() }
        h.host.seed(peer())

        h.deliver(ChatEdit(id = "m1", text = "edited", senderId = "peer", senderKey = "wrong-key"))
        h.deliver(ChatDelete(id = "m1", senderId = "peer", senderKey = "wrong-key"))
        assertTrue(h.host.textEdits.isEmpty())
        assertTrue(h.host.removed.isEmpty())

        h.host.seed(peer(id = "no-sender", senderId = " "))
        h.deliver(ChatEdit(id = "no-sender", text = "edited", senderId = " ", senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "no-sender", senderId = " ", senderKey = "peer-key"))
        assertTrue(h.host.textEdits.isEmpty())
        assertTrue(h.host.removed.isEmpty())
    }

    @Test
    fun `repeated typing frames cancel previous expiration`() = runTest {
        val h = Harness(this).apply { start() }

        h.deliver(Typing(active = true, senderId = "peer"))
        advanceTimeBy(1_000)
        h.deliver(Typing(active = true, senderId = "peer"))
        advanceTimeBy(ChatInbox.TYPING_EXPIRE_MS - 1_000)
        runCurrent()
        assertEquals(listOf(true, true), h.host.typing)
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf(true, true, false), h.host.typing)
    }
}
