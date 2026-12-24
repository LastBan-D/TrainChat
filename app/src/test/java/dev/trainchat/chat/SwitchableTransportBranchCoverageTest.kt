package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Pong
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.ReadyState
import dev.trainchat.proto.Role
import dev.trainchat.proto.Typing
import dev.trainchat.transport.FakeLinkPair
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Additional authenticated frame, relay and fallback-peer coverage for [SwitchableTransport]. */
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchableTransportBranchCoverageTest {

    private fun TestScope.connect(id: String = "guest"): Pair<MessageSession, MessageSession> {
        val link = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val hostSession = MessageSession(
            channel = link.a,
            local = DeviceInfo(role = Role.HOST, name = "Host", id = "host"),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guestSession = MessageSession(
            channel = link.b,
            local = DeviceInfo(role = Role.GUEST, name = id, id = id),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        hostSession.start()
        guestSession.start()
        runCurrent()
        return hostSession to guestSession
    }

    private fun TestScope.hostTransport(): SwitchableTransport {
        val transport = SwitchableTransport(backgroundScope)
        transport.configureLocal("host", "Host")
        return transport
    }

    private fun TestScope.collect(transport: SwitchableTransport): MutableList<Message> {
        val received = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.incoming.collect { received += it }
        }
        return received
    }

    private fun sign(
        message: Message,
        roomId: String,
        identity: DeviceIdentity = SoftwareDeviceIdentity,
    ): Message {
        val key = identity.publicKeyBase64()
        return when (message) {
            is ChatMessageWire -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is ChatEdit -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is ChatDelete -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is Reaction -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is ChatImageChunk -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is ChatAck -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is PlaybackCommand -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            is MediaUpdate -> message.copy(senderKey = key).let {
                it.copy(signature = identity.sign(canonicalPayload(roomId, it)))
            }
            else -> message
        }
    }

    @Test
    fun `guest accepts signed host frames of every type and signed media update`() = runTest {
        val domain = "ab".repeat(32)
        val (hostSession, guestSession) = connect("host")
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        val received = collect(guest)
        guest.setRoomBinding("room-a", domain)
        guest.attach(guestSession)
        runCurrent()

        val media = MediaInfo(name = "movie.mp4", sizeBytes = 12L, sha256 = "hash")
        val frames = listOf(
            ChatMessageWire(id = "w1", text = "hello", sentAtMillis = 1L, senderId = "host"),
            ChatEdit(id = "w1", text = "edited", senderId = "host"),
            ChatDelete(id = "w1", senderId = "host"),
            Reaction(messageId = "w1", emoji = "👍", senderId = "host", senderName = "Host"),
            ChatImageChunk(messageId = "w1", index = 0, total = 1, data = "AAAA", senderId = "host"),
            ChatAck(id = "w1", read = true, senderId = "host", to = "guest"),
            PlaybackCommand(action = PlaybackAction.PLAY, positionMs = 500L, senderId = "host"),
            MediaUpdate(media = media, requestAnchor = false, senderId = "host"),
            Typing(active = true, senderId = "host", senderName = "Host"),
            Pong(nonce = 7L, receivedAtNanos = 8L, sentAtNanos = 9L),
        )
        frames.forEach { hostSession.send(sign(it, domain)) }
        runCurrent()

        assertEquals(listOf("w1"), received.filterIsInstance<ChatMessageWire>().map { it.id })
        assertEquals("edited", received.filterIsInstance<ChatEdit>().single().text)
        assertEquals("w1", received.filterIsInstance<ChatDelete>().single().id)
        assertEquals("w1", received.filterIsInstance<Reaction>().single().messageId)
        assertEquals("w1", received.filterIsInstance<ChatImageChunk>().single().messageId)
        assertEquals("w1", received.filterIsInstance<ChatAck>().single().id)
        assertEquals(500L, received.filterIsInstance<PlaybackCommand>().single().positionMs)
        assertEquals(media, received.filterIsInstance<MediaUpdate>().single().media)
        assertEquals(media, guestSession.peer.value?.media)
        assertTrue(received.any { it is Typing && it.active })
        assertEquals(7L, received.filterIsInstance<Pong>().single().nonce)
    }

    @Test
    fun `host relays authenticated guest frames and updates media with anchor request`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        val (secondHost, secondGuest) = connect("second")
        val host = hostTransport()
        val second = SwitchableTransport(backgroundScope).apply { configureLocal("second", "Second") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        second.attach(secondGuest)
        runCurrent()

        val hostIncoming = collect(host)
        val relayed = collect(second)
        val anchors = mutableListOf<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            host.anchorRequests.collect { anchors += it }
        }
        runCurrent()

        val media = MediaInfo(name = "movie.mp4", sizeBytes = 12L, sha256 = "hash")
        firstGuest.send(ChatAck(id = "bad-ack", read = true, senderId = "first", to = "host"))
        firstGuest.send(MediaUpdate(media = MediaInfo(name = "fake"), senderId = "first"))
        firstGuest.send(Pong(nonce = 1L, receivedAtNanos = 2L, sentAtNanos = 3L))
        firstGuest.send(sign(ChatMessageWire(id = "wire", text = "hi", sentAtMillis = 1L, senderId = "first"), ""))
        firstGuest.send(sign(ChatAck(id = "ack1", read = true, senderId = "first", to = "host"), ""))
        firstGuest.send(sign(MediaUpdate(media = media, requestAnchor = true, senderId = "first"), ""))
        firstGuest.send(ReadyState(true))
        runCurrent()

        assertEquals(listOf("wire"), hostIncoming.filterIsInstance<ChatMessageWire>().map { it.id })
        assertEquals(listOf("ack1"), hostIncoming.filterIsInstance<ChatAck>().map { it.id })
        assertTrue(hostIncoming.none { it is MediaUpdate })
        assertTrue(hostIncoming.none { it is Pong })
        assertTrue(relayed.any { it is ChatMessageWire && it.id == "wire" })
        assertTrue(relayed.any { it is ChatAck && it.id == "ack1" })
        assertTrue(relayed.none { it is ChatAck && it.id == "bad-ack" })
        assertTrue(relayed.none { it is MediaUpdate })
        assertEquals(media, host.mediaForPeer("first"))
        assertEquals(media, firstHost.peer.value?.media)
        assertEquals(1, anchors.size)
        assertTrue(host.participants.value.first { it.id == "first" }.ready)
    }

    @Test
    fun `guest attach with peerless session uses fallback guest info and detach cancels job`() = runTest {
        val link = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val pending = MessageSession(
            channel = link.a,
            local = DeviceInfo(role = Role.GUEST, name = "Pending", id = "pending"),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }

        guest.attach(pending)
        runCurrent()
        assertEquals(1, guest.activePeerJobCountForTest())
        val info = guest.peerInfo("")
        assertNotNull(info)
        assertEquals("Гость", info?.name)
        assertNull(guest.mediaForPeer(""))

        guest.detach(pending)
        assertEquals(0, guest.activePeerJobCountForTest())
        assertNull(guest.peerInfo(""))
        assertTrue(guest.participants.value.isEmpty())
    }
}
