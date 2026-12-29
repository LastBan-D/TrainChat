package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Hello
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Role
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.SystemEventKind
import dev.trainchat.proto.Typing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Targets inbound frame validation, dedup, acknowledgement and rejection guards in [ChatInbox]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatInboxCoverageTest {

    private inner class Harness(
        private val testScope: TestScope,
        maxTrackedIds: Int = 32,
        imageValidator: (String) -> Boolean = { true },
    ) {
        val events = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 256)
        val sent = mutableListOf<Message>()
        val host = FakeHost()
        var now = 1_700_000_000_000L
        var ready = true
        var session: ChatSessionSnapshot? = ChatSessionSnapshot("room-a", 1)
        var currentSession = true
        var sysSeq = 0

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
            clock = { now },
            newId = { "sys-${sysSeq++}" },
            localId = "me",
            maxTrackedIds = maxTrackedIds,
            imageDispatcher = UnconfinedTestDispatcher(testScope.testScheduler),
            imageValidator = imageValidator,
            isReady = { ready },
            host = host,
            signAck = { it },
            systemText = ChatInbox::defaultSystemText,
        )
        var receiveJob: Job? = null

        fun start() {
            receiveJob = inbox.start()
            testScope.runCurrent()
        }

        suspend fun deliver(message: Message, roomId: String? = null) {
            events.emit(RoomIncomingEvent(roomId, message))
            testScope.runCurrent()
        }
    }

    private inner class FakeHost : ChatInbox.Host {
        override val messages: List<ChatMessage> get() = records
        val records = mutableListOf<ChatMessage>()
        val appended = mutableListOf<ChatMessage>()
        val statusUpdates = mutableListOf<Pair<String, MessageStatus>>()
        val textEdits = mutableListOf<Pair<String, String>>()
        val addedReactions = mutableListOf<Triple<String, String, String>>()
        val removed = mutableListOf<String>()
        val replacedImages = mutableListOf<Pair<String, String>>()
        val typing = mutableListOf<Boolean>()
        val unreadCounts = mutableListOf<Int>()
        val unreadIncrements = mutableListOf<Int>()

        var appendResult = true
        var addReactionResult = true
        var replaceImageResult = true

        override fun captureSession(): ChatSessionSnapshot? = harness.session

        override fun isCurrentSession(session: ChatSessionSnapshot): Boolean = harness.currentSession &&
            session == harness.session

        override suspend fun findMessage(session: ChatSessionSnapshot, id: String): ChatMessage? = records.firstOrNull { it.id == id }

        override suspend fun append(session: ChatSessionSnapshot, message: ChatMessage): Boolean {
            if (!appendResult) return false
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

        override suspend fun addReaction(
            session: ChatSessionSnapshot,
            messageId: String,
            emoji: String,
            key: String,
        ): Boolean {
            if (!addReactionResult) return false
            addedReactions += Triple(messageId, emoji, key)
            return true
        }

        override suspend fun removeMessage(session: ChatSessionSnapshot, id: String): Boolean {
            removed += id
            return true
        }

        override fun setUnread(session: ChatSessionSnapshot, count: Int) {
            unreadCounts += count
        }

        override fun incrementUnread(session: ChatSessionSnapshot) {
            unreadIncrements += 1
        }

        override fun setPeerTyping(session: ChatSessionSnapshot, active: Boolean) {
            typing += active
        }

        override suspend fun replaceImage(session: ChatSessionSnapshot, messageId: String, base64: String): Boolean {
            replacedImages += messageId to base64
            return replaceImageResult
        }

        fun seed(message: ChatMessage) {
            records += message
        }
    }

    private lateinit var harness: Harness

    private fun TestScope.harness(
        maxTrackedIds: Int = 32,
        imageValidator: (String) -> Boolean = { true },
    ): Harness {
        harness = Harness(this, maxTrackedIds, imageValidator)
        return harness
    }

    private fun incoming(
        id: String = "m1",
        text: String = "hello",
        sentAtMillis: Long = 1_000L,
        replyTo: String? = null,
        imageBase64: String? = null,
        imageChunks: Int? = null,
        senderId: String? = "peer",
        senderName: String? = "Peer",
        senderKey: String? = "peer-key",
    ) = ChatMessageWire(
        id = id,
        text = text,
        sentAtMillis = sentAtMillis,
        replyTo = replyTo,
        imageBase64 = imageBase64,
        imageChunks = imageChunks,
        senderId = senderId,
        senderName = senderName,
        senderKey = senderKey,
    )

    private fun peerMessage(
        id: String = "m1",
        text: String = "hello",
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = "peer",
        senderKey: String? = "peer-key",
        imageBase64: String? = null,
        imagePending: Boolean = false,
        isMine: Boolean = false,
        isSystem: Boolean = false,
        reactionKeys: List<String> = emptyList(),
        reactions: Map<String, Int> = emptyMap(),
    ) = ChatMessage(
        id = id,
        text = text,
        sentAtMillis = 1_000L,
        isMine = isMine,
        status = status,
        senderId = senderId,
        senderKey = senderKey,
        imageBase64 = imageBase64,
        imagePending = imagePending,
        isSystem = isSystem,
        reactionKeys = reactionKeys,
        reactions = reactions,
    )

    @Test
    fun `incoming frames with blank or overlong id are ignored`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(id = ""))
        h.deliver(incoming(id = "   "))
        h.deliver(incoming(id = "x".repeat(ChatInbox.MAX_ID_CHARS + 1)))

        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
        assertEquals(0, h.inbox.seenCount())
    }

    @Test
    fun `incoming frame with blank or overlong replyTo is ignored`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(id = "blank-reply", replyTo = " "))
        h.deliver(incoming(id = "long-reply", replyTo = "r".repeat(ChatInbox.MAX_ID_CHARS + 1)))

        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `incoming frame with overlong senderKey is ignored`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(senderKey = "k".repeat(ChatInbox.MAX_SENDER_KEY_CHARS + 1)))

        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `incoming frame with both inline and chunked image is rejected`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(imageBase64 = "AAAA", imageChunks = 2))

        assertTrue(h.host.appended.isEmpty())
        assertEquals(0, h.inbox.pendingImageCount())
    }

    @Test
    fun `incoming chunk count outside allowed range is rejected`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(id = "zero", imageChunks = 0))
        h.deliver(incoming(id = "too-many", imageChunks = ChatInbox.MAX_IMAGE_CHUNKS + 1))

        assertTrue(h.host.appended.isEmpty())
        assertEquals(0, h.inbox.pendingImageCount())
    }

    @Test
    fun `chunked header without senderId or senderKey is rejected`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(id = "no-id", imageChunks = 2, senderId = null))
        h.deliver(incoming(id = "blank-id", imageChunks = 2, senderId = " "))
        h.deliver(incoming(id = "no-key", imageChunks = 2, senderKey = null))
        h.deliver(incoming(id = "blank-key", imageChunks = 2, senderKey = " "))

        assertTrue(h.host.appended.isEmpty())
        assertEquals(0, h.inbox.pendingImageCount())
    }

    @Test
    fun `invalid inline image is dropped while valid inline image is appended`() = runTest {
        val h = harness(imageValidator = { it == "SAFE" }).apply { start() }

        h.deliver(incoming(id = "bad", imageBase64 = "UNSAFE"))
        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())

        h.deliver(incoming(id = "good", imageBase64 = "SAFE"))
        assertEquals(listOf("good"), h.host.appended.map { it.id })
        assertEquals(listOf("good"), h.sent.filterIsInstance<ChatAck>().map { it.id })
    }

    @Test
    fun `image validation exception does not stop following incoming messages`() = runTest {
        var failValidation = true
        val h = harness(
            imageValidator = {
                if (failValidation) throw IllegalStateException("injected image validation failure")
                true
            },
        ).apply { start() }

        h.deliver(incoming(id = "bad-photo", imageBase64 = "AAAA"))
        failValidation = false
        h.deliver(incoming(id = "after", text = "still received"))

        assertEquals(listOf("after"), h.host.appended.map { it.id })
        assertEquals(listOf("after"), h.sent.filterIsInstance<ChatAck>().map { it.id })
        assertFalse(h.inbox.wasReceived("bad-photo"))
        assertTrue(h.inbox.wasReceived("after"))
    }

    @Test
    fun `receive start is idempotent while active and close prevents restart`() = runTest {
        val h = harness()
        val first = h.inbox.start()
        val duplicate = h.inbox.start()
        testScheduler.runCurrent()

        assertSame(first, duplicate)
        h.deliver(incoming(id = "once"))
        assertEquals(listOf("once"), h.host.appended.map { it.id })
        assertEquals(listOf("once"), h.sent.filterIsInstance<ChatAck>().map { it.id })

        h.inbox.close()
        val afterClose = h.inbox.start()
        h.deliver(incoming(id = "ignored-after-close"))

        assertTrue(afterClose.isCancelled)
        assertEquals(listOf("once"), h.host.appended.map { it.id })
    }

    @Test
    fun `cancellation from event processing is propagated and stops that subscription`() = runTest {
        val h = harness(imageValidator = { throw CancellationException("cancel validation") }).apply { start() }

        h.deliver(incoming(id = "cancelled-photo", imageBase64 = "AAAA"))
        h.deliver(incoming(id = "after-cancel"))

        assertTrue(h.receiveJob?.isCancelled == true)
        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `incoming chunked header with valid sender registers pending assembly`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(id = "photo", imageChunks = 2))

        assertEquals(listOf("photo"), h.host.appended.map { it.id })
        assertTrue(h.host.appended.single().imagePending)
        assertEquals(1, h.inbox.pendingImageCount())
        assertTrue(h.sent.none { it is ChatAck })
    }

    @Test
    fun `incoming frame is dropped when session is no longer current`() = runTest {
        val h = harness().apply { start() }
        h.currentSession = false

        h.deliver(incoming())

        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `retry of duplicate message with changed text or replyTo is ignored`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage())
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(incoming(text = "different"))
        h.deliver(incoming(replyTo = "other"))
        h.deliver(incoming(senderId = "someone-else"))
        h.deliver(incoming(senderKey = "other-key"))

        assertTrue(h.sent.isEmpty())
        assertEquals(1, h.host.records.size)
    }

    @Test
    fun `retry of own duplicate message is ignored`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(isMine = true))

        h.deliver(incoming())

        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `duplicate text retry sends delivered ack and read retry sends read ack`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "delivered", status = MessageStatus.Delivered))
        h.host.seed(peerMessage(id = "read", status = MessageStatus.Read))
        h.host.seed(peerMessage(id = "incomplete", status = MessageStatus.Read, imagePending = true))
        h.inbox.rememberAll(listOf("delivered", "read", "incomplete"))

        h.deliver(incoming(id = "delivered"))
        h.deliver(incoming(id = "read"))
        h.deliver(incoming(id = "incomplete"))

        assertEquals(
            listOf(false, true, false),
            h.sent.filterIsInstance<ChatAck>().map { it.read },
        )
    }

    @Test
    fun `duplicate chunked header with completed image replies with stored ack`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(imageBase64 = "AAAA", status = MessageStatus.Read))
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(incoming(imageChunks = 2))

        val ack = h.sent.filterIsInstance<ChatAck>().single()
        assertEquals("m1", ack.id)
        assertTrue(ack.read)
        assertEquals(0, h.inbox.pendingImageCount())
    }

    @Test
    fun `duplicate text retry does not send ack when existing photo is present`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(imageBase64 = "AAAA"))
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(incoming())

        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `duplicate inline photo restores read acknowledgment only for matching image`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(imageBase64 = "AAAA", status = MessageStatus.Read))
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(incoming(imageBase64 = "BBBB"))
        assertTrue(h.sent.isEmpty())
        h.deliver(incoming(imageBase64 = "AAAA"))

        val ack = h.sent.filterIsInstance<ChatAck>().single()
        assertEquals("m1", ack.id)
        assertTrue(ack.read)
        assertTrue(h.host.appended.isEmpty())
    }

    @Test
    fun `failed append does not record seen id or send ack`() = runTest {
        val h = harness().apply { start() }
        h.host.appendResult = false

        h.deliver(incoming())

        assertEquals(0, h.inbox.seenCount())
        assertTrue(h.sent.isEmpty())
        assertEquals(0, h.host.unreadIncrements.size)
    }

    @Test
    fun `safePeerTimestamp replaces skewed past and future timestamps with now`() = runTest {
        val h = harness().apply { start() }
        val now = h.now
        val tooOld = now - ChatInbox.MAX_PAST_TIMESTAMP_SKEW_MS - 1_000L
        val tooFuture = now + ChatInbox.MAX_FUTURE_TIMESTAMP_SKEW_MS + 1_000L

        h.deliver(incoming(id = "old", sentAtMillis = tooOld))
        h.deliver(incoming(id = "future", sentAtMillis = tooFuture))
        h.deliver(incoming(id = "valid", sentAtMillis = now - 1_000L))

        assertEquals(
            mapOf("old" to now, "future" to now, "valid" to now - 1_000L),
            h.host.appended.associate { it.id to it.sentAtMillis },
        )
    }

    @Test
    fun `active typing expires and resets peer typing state`() = runTest {
        val h = harness().apply { start() }

        h.deliver(Typing(active = true, senderId = "peer", senderName = "Peer"))
        assertEquals(listOf(true), h.host.typing)

        advanceTimeBy(ChatInbox.TYPING_EXPIRE_MS)
        runCurrent()
        assertEquals(listOf(true, false), h.host.typing)
    }

    @Test
    fun `typing with oversized sender metadata is ignored`() = runTest {
        val h = harness().apply { start() }

        h.deliver(Typing(active = true, senderId = "s".repeat(ChatInbox.MAX_ID_CHARS + 1)))
        h.deliver(Typing(active = true, senderName = "n".repeat(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS + 1)))

        assertTrue(h.host.typing.isEmpty())
    }

    @Test
    fun `clearSession cancels typing expiration`() = runTest {
        val h = harness().apply { start() }
        h.deliver(Typing(active = true, senderId = "peer"))

        h.inbox.clearSession()
        advanceTimeBy(ChatInbox.TYPING_EXPIRE_MS)
        runCurrent()

        assertEquals(listOf(true), h.host.typing)
    }

    @Test
    fun `frames are gated by readiness null session and room mismatch`() = runTest {
        val h = harness().apply { start() }

        h.ready = false
        h.deliver(incoming(id = "not-ready"))
        h.session = null
        h.ready = true
        h.deliver(incoming(id = "no-session"))
        h.session = ChatSessionSnapshot("room-a", 1)
        h.deliver(incoming(id = "wrong-room"), roomId = "room-b")
        h.deliver(Hello(role = Role.GUEST, deviceName = "Guest"))

        assertTrue(h.host.appended.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `ack guards reject invalid ids missing sender wrong target and non-own messages`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "foreign"))
        h.host.seed(peerMessage(id = "mine", isMine = true, status = MessageStatus.Read))
        h.host.seed(peerMessage(id = "failed", isMine = true, status = MessageStatus.Failed))

        h.deliver(ChatAck(id = "", senderId = "peer", to = "me"))
        h.deliver(ChatAck(id = "x".repeat(ChatInbox.MAX_ID_CHARS + 1), senderId = "peer", to = "me"))
        h.deliver(ChatAck(id = "unknown", to = "me"))
        h.deliver(ChatAck(id = "unknown", senderId = " ", to = "me"))
        h.deliver(ChatAck(id = "unknown", senderId = "peer", to = "other"))
        h.deliver(ChatAck(id = "foreign", senderId = "peer", to = "me"))
        h.deliver(ChatAck(id = "mine", senderId = "peer", to = "me", read = false))
        h.deliver(ChatAck(id = "failed", senderId = "peer", to = "me", read = true))

        assertTrue(h.host.statusUpdates.isEmpty())
    }

    @Test
    fun `valid delivered and read acks update own message status`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "m1", isMine = true, status = MessageStatus.Sent))

        h.deliver(ChatAck(id = "m1", senderId = "peer", to = "me", read = false))
        h.deliver(ChatAck(id = "m1", senderId = "peer", to = "me", read = true))

        assertEquals(
            listOf("m1" to MessageStatus.Delivered, "m1" to MessageStatus.Read),
            h.host.statusUpdates,
        )
    }

    @Test
    fun `edit guards reject malformed frames and unauthorized authors`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "foreign"))
        h.host.seed(peerMessage(id = "mine", isMine = true))
        h.host.seed(peerMessage(id = "system", isSystem = true))
        h.host.seed(peerMessage(id = "legacy", senderId = null, senderKey = null))
        h.host.seed(peerMessage(id = "no-key", senderKey = null))

        h.deliver(ChatEdit(id = "", text = "new", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatEdit(id = "e".repeat(129), text = "new"))
        h.deliver(ChatEdit(id = "foreign", text = " "))
        h.deliver(ChatEdit(id = "foreign", text = "x".repeat(ChatRepository.MAX_TEXT_CHARS + 1)))
        h.deliver(ChatEdit(id = "foreign", text = "new", senderId = "s".repeat(129)))
        h.deliver(ChatEdit(id = "unknown", text = "new"))
        h.deliver(ChatEdit(id = "mine", text = "new", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatEdit(id = "system", text = "new", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatEdit(id = "legacy", text = "new", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatEdit(id = "foreign", text = "new", senderId = "other", senderKey = "peer-key"))
        h.deliver(ChatEdit(id = "no-key", text = "new", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatEdit(id = "foreign", text = "new", senderId = "peer", senderKey = "other-key"))

        assertTrue(h.host.textEdits.isEmpty())
    }

    @Test
    fun `authenticated peer edit is applied`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage())

        h.deliver(ChatEdit(id = "m1", text = "edited", senderId = "peer", senderKey = "peer-key"))

        assertEquals(listOf("m1" to "edited"), h.host.textEdits)
    }

    @Test
    fun `delete guards reject malformed frames and unauthorized authors`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "foreign"))
        h.host.seed(peerMessage(id = "mine", isMine = true))
        h.host.seed(peerMessage(id = "system", isSystem = true))
        h.host.seed(peerMessage(id = "legacy", senderId = null, senderKey = null))
        h.host.seed(peerMessage(id = "no-key", senderKey = null))

        h.deliver(ChatDelete(id = ""))
        h.deliver(ChatDelete(id = "d".repeat(129)))
        h.deliver(ChatDelete(id = "unknown"))
        h.deliver(ChatDelete(id = "foreign", senderId = "s".repeat(129), senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "mine", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "system", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "legacy", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "foreign", senderId = "other", senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "no-key", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatDelete(id = "foreign", senderId = "peer", senderKey = "other-key"))

        assertTrue(h.host.removed.isEmpty())
    }

    @Test
    fun `authenticated peer delete removes message`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage())

        h.deliver(ChatDelete(id = "m1", senderId = "peer", senderKey = "peer-key"))

        assertEquals(listOf("m1"), h.host.removed)
    }

    @Test
    fun `reaction guards reject malformed frames and unknown messages without consuming dedup`() = runTest {
        val h = harness(maxTrackedIds = 4).apply { start() }
        h.host.seed(peerMessage())

        h.deliver(Reaction(messageId = "", emoji = "👍", senderId = "peer"))
        h.deliver(Reaction(messageId = "m".repeat(129), emoji = "👍", senderId = "peer"))
        h.deliver(Reaction(messageId = "m1", emoji = " "))
        h.deliver(Reaction(messageId = "m1", emoji = "123456789", senderId = "peer"))
        h.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "peer", senderName = "n".repeat(33)))
        h.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "s".repeat(129)))
        h.deliver(Reaction(messageId = "unknown", emoji = "👍", senderId = "peer"))

        assertTrue(h.host.addedReactions.isEmpty())
        assertEquals(0, h.inbox.reactionCount())
    }

    @Test
    fun `duplicate and limit reactions are rejected`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(
            peerMessage(
                reactionKeys = listOf("peer|m1|👍"),
                reactions = mapOf("👍" to 1),
            ),
        )
        h.host.seed(
            peerMessage(
                id = "full-keys",
                reactionKeys = (0 until ChatRepository.MAX_REACTION_KEYS - 1).map { "k$it" } + "peer|full-keys|🎉",
            ),
        )
        h.host.seed(
            peerMessage(
                id = "full-counts",
                reactions = (0 until ChatRepository.MAX_REACTION_KEYS).associate { "e$it" to 1 },
            ),
        )

        h.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "peer"))
        h.deliver(Reaction(messageId = "full-keys", emoji = "🎉", senderId = "peer"))
        h.deliver(Reaction(messageId = "full-counts", emoji = "🎉", senderId = "peer"))

        assertTrue(h.host.addedReactions.isEmpty())
    }

    @Test
    fun `failed reaction append does not consume dedup key`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage())
        h.host.addReactionResult = false

        h.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "peer"))
        assertEquals(0, h.inbox.reactionCount())

        h.host.addReactionResult = true
        h.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = "peer"))

        assertEquals(1, h.host.addedReactions.size)
        assertEquals(1, h.inbox.reactionCount())
    }

    @Test
    fun `system event appends localized text for every known kind and ignores unknown ones`() = runTest {
        val h = harness().apply { start() }

        h.deliver(SystemEvent(SystemEventKind.Join, "Alice"))
        h.deliver(SystemEvent(SystemEventKind.Leave, "Alice"))
        h.deliver(SystemEvent(SystemEventKind.Play, "Alice"))
        h.deliver(SystemEvent(SystemEventKind.Pause, "Alice"))
        h.deliver(SystemEvent(SystemEventKind.Unknown("something"), "Alice"))
        h.deliver(SystemEvent(SystemEventKind.Join, null))
        h.deliver(SystemEvent(SystemEventKind.Join, " ".repeat(3)))
        h.deliver(SystemEvent(SystemEventKind.Join, "A".repeat(dev.trainchat.proto.MAX_DEVICE_NAME_CHARS + 1)))

        assertEquals(
            listOf(
                "Alice joined the room",
                "Alice left the room",
                "Alice started playback",
                "Alice paused playback",
                "Participant joined the room",
                "Participant joined the room",
                "Participant joined the room",
            ),
            h.host.appended.map { it.text },
        )
        assertTrue(h.host.appended.all { it.isSystem && !it.isMine })
    }

    @Test
    fun `image chunk from unknown message or already assembled photo is ignored`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "assembled", imageBase64 = "AAAA"))

        h.deliver(ChatImageChunk(messageId = "unknown", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatImageChunk(messageId = "assembled", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = "peer-key"))

        assertTrue(h.host.replacedImages.isEmpty())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `image chunk with blank or mismatched sender identity is ignored`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(imagePending = true))

        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = null, senderKey = "peer-key"))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = " ", senderKey = "peer-key"))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "other", senderKey = "peer-key"))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = null))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = " "))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = "other-key"))

        assertTrue(h.host.replacedImages.isEmpty())
        assertEquals(0, h.inbox.pendingImageCount())
    }

    @Test
    fun `assembled image ack is read only when stored message was already read and complete`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "was-read", status = MessageStatus.Read, imagePending = true))
        h.host.seed(peerMessage(id = "was-delivered", status = MessageStatus.Delivered, imagePending = true))
        h.inbox.rememberAll(listOf("was-read", "was-delivered"))

        h.deliver(incoming(id = "was-read", imageChunks = 1))
        h.deliver(incoming(id = "was-delivered", imageChunks = 1))
        h.deliver(ChatImageChunk(messageId = "was-read", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = "peer-key"))
        h.deliver(ChatImageChunk(messageId = "was-delivered", index = 0, total = 1, data = "BB", senderId = "peer", senderKey = "peer-key"))

        assertEquals(
            listOf("was-read" to "AA", "was-delivered" to "BB"),
            h.host.replacedImages,
        )
        assertEquals(
            listOf(false, false),
            h.sent.filterIsInstance<ChatAck>().map { it.read },
        )
    }

    @Test
    fun `image chunk does not send ack when replaceImage fails`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(imagePending = true))
        h.host.replaceImageResult = false

        h.deliver(incoming(imageChunks = 1))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = "peer-key"))

        assertEquals(listOf("m1" to "AA"), h.host.replacedImages)
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `ack is not sent when session becomes stale or author is blank`() = runTest {
        val h = harness().apply { start() }

        h.deliver(incoming(id = "no-author", senderId = null, senderKey = "peer-key"))
        assertTrue(h.sent.isEmpty())

        h.currentSession = false
        h.deliver(incoming(id = "stale", senderId = "peer", senderKey = "peer-key"))
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `duplicate chunked header from wrong sender does not restart assembly`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(imagePending = true))
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(incoming(imageChunks = 1, senderId = null))
        h.deliver(incoming(imageChunks = 1, senderId = "other"))
        h.deliver(incoming(imageChunks = 1, senderKey = null))

        assertEquals(0, h.inbox.pendingImageCount())
        assertTrue(h.sent.isEmpty())
    }

    @Test
    fun `read ack on an already read message is not downgraded`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "m1", isMine = true, status = MessageStatus.Read))

        h.deliver(ChatAck(id = "m1", senderId = "peer", to = "me", read = false))

        assertTrue(h.host.statusUpdates.isEmpty())
    }

    @Test
    fun `inactive typing clears state without scheduling expiration`() = runTest {
        val h = harness().apply { start() }

        h.deliver(Typing(active = false, senderId = "peer"))
        advanceTimeBy(ChatInbox.TYPING_EXPIRE_MS)
        runCurrent()

        assertEquals(listOf(false), h.host.typing)
    }

    @Test
    fun `reaction without senderId is attributed to an empty sender key`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage())

        h.deliver(Reaction(messageId = "m1", emoji = "👍", senderId = null))

        assertEquals(listOf(Triple("m1", "👍", "|m1|👍")), h.host.addedReactions)
    }

    @Test
    fun `assembled image ack is read when message was already read and complete`() = runTest {
        val h = harness().apply { start() }
        h.host.seed(peerMessage(id = "m1", status = MessageStatus.Read, imagePending = false))
        h.inbox.rememberAll(listOf("m1"))

        h.deliver(incoming(imageChunks = 1))
        h.deliver(ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "peer", senderKey = "peer-key"))

        val ack = h.sent.filterIsInstance<ChatAck>().single()
        assertTrue(ack.read)
        assertEquals("AA", h.host.replacedImages.single().second)
    }

    @Test
    fun `local reaction helpers track and forget keys`() = runTest {
        val h = harness().apply { start() }

        assertFalse(h.inbox.hasLocalReaction("m1", "👍"))
        assertTrue(h.inbox.rememberLocalReaction("m1", "👍"))
        assertTrue(h.inbox.hasLocalReaction("m1", "👍"))
        assertFalse(h.inbox.rememberLocalReaction("m1", "👍"))
        h.inbox.forgetLocalReaction("m1", "👍")
        assertFalse(h.inbox.hasLocalReaction("m1", "👍"))
        h.inbox.removePendingImage("unknown")
    }
}
