package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers remaining address-book/ack branches in [ChatInbox], including the default findMessage. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatInboxBranchCoverageTest {

    private open class BaseHost(protected val harness: Harness) : ChatInbox.Host {
        val records = mutableListOf<ChatMessage>()
        val appended = mutableListOf<ChatMessage>()
        var onAppend: (() -> Unit)? = null

        override val messages: List<ChatMessage> get() = records
        override fun captureSession(): ChatSessionSnapshot? = harness.session
        override fun isCurrentSession(session: ChatSessionSnapshot): Boolean =
            harness.current && session == harness.session

        override suspend fun append(session: ChatSessionSnapshot, message: ChatMessage): Boolean {
            records += message
            appended += message
            onAppend?.invoke()
            return true
        }

        override suspend fun updateStatus(session: ChatSessionSnapshot, id: String, status: MessageStatus): Boolean =
            true

        override suspend fun editText(session: ChatSessionSnapshot, id: String, text: String): Boolean = true

        override suspend fun addReaction(
            session: ChatSessionSnapshot,
            messageId: String,
            emoji: String,
            key: String,
        ): Boolean = true

        override suspend fun removeMessage(session: ChatSessionSnapshot, id: String): Boolean = true
        override fun setUnread(session: ChatSessionSnapshot, count: Int) = Unit
        override fun incrementUnread(session: ChatSessionSnapshot) = Unit
        override fun setPeerTyping(session: ChatSessionSnapshot, active: Boolean) = Unit
        override suspend fun replaceImage(session: ChatSessionSnapshot, messageId: String, base64: String): Boolean = true
    }

    private inner class DefaultFindHost(harness: Harness) : BaseHost(harness)

    private inner class RecordingHost(harness: Harness) : BaseHost(harness) {
        override suspend fun findMessage(session: ChatSessionSnapshot, id: String): ChatMessage? =
            records.firstOrNull { it.id == id }
    }

    private inner class Harness(
        val testScope: TestScope,
        useDefaultFind: Boolean = false,
    ) {
        val events = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 256)
        val sent = mutableListOf<Message>()
        var ready = true
        var current = true
        var session = ChatSessionSnapshot("room-a", 1)
        val host: BaseHost = if (useDefaultFind) DefaultFindHost(this) else RecordingHost(this)
        private val transport = object : RoomTransport {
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
            isReady = { ready },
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

    private fun incoming(
        id: String = "m1",
        senderId: String? = "peer",
        senderKey: String? = "peer-key",
    ) = ChatMessageWire(
        id = id,
        text = "hello",
        sentAtMillis = 1_000L,
        senderId = senderId,
        senderKey = senderKey,
    )

    @Test
    fun `default findMessage locates appended and stored messages for duplicate retries`() = runTest {
        val h = Harness(this, useDefaultFind = true).apply { start() }

        h.deliver(incoming("m1"))
        assertEquals(1, h.host.records.size)
        assertEquals(listOf("m1"), h.sent.filterIsInstance<ChatAck>().map { it.id })
        assertTrue(h.sent.filterIsInstance<ChatAck>().single().read.not())
        h.sent.clear()

        h.host.records[0] = h.host.records[0].copy(status = MessageStatus.Read)
        h.deliver(incoming("m1"))
        assertEquals(1, h.host.records.size)
        val retry = h.sent.filterIsInstance<ChatAck>().single()
        assertEquals("m1", retry.id)
        assertTrue(retry.read)
    }

    @Test
    fun `ack is skipped when append invalidates the current session`() = runTest {
        val h = Harness(this).apply { start() }
        h.host.onAppend = { h.current = false }

        h.deliver(incoming("m1"))

        assertEquals(listOf("m1"), h.host.appended.map { it.id })
        assertTrue(h.sent.isEmpty())
    }
}
