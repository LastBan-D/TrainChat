package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Hello
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageCodec
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Participant
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackAnchorMessage
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Role
import dev.trainchat.proto.RoomParticipants
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.SystemEventKind
import dev.trainchat.proto.Typing
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.FakeLinkPair
import dev.trainchat.transport.FrameChannel
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Targets roster conflicts, compat verification, relay rejection and delivery failures. */
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchableTransportCoverageTest {

    private class EphemeralIdentity : DeviceIdentity {
        private val keys = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        override fun publicKeyBase64(): String = Base64.getEncoder().encodeToString(keys.public.encoded)

        override fun sign(data: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(data)
            Base64.getEncoder().encodeToString(sign())
        }
    }

    /** Rewrites Hello frames in one direction to emulate 2.4.0/2.4.1 peers without keyProofV2. */
    private class StripV2Proof(
        private val delegate: FrameChannel,
    ) : FrameChannel {
        override val incoming: Flow<ByteArray> = delegate.incoming.map { bytes ->
            val message = MessageCodec.decode(bytes)
            if (message is Hello && !message.keyProofV2.isNullOrBlank()) {
                MessageCodec.encode(message.copy(keyProofV2 = null))
            } else {
                bytes
            }
        }

        override suspend fun send(payload: ByteArray) = delegate.send(payload)
    }

    /** Fails send after a configurable number of successful frames. */
    private class FailingChannel(
        private val delegate: FrameChannel,
        private val failFromCall: Int = 2,
    ) : FrameChannel {
        var calls = 0
        var failure: Throwable = IllegalStateException("peer link lost")

        override val incoming: Flow<ByteArray> = delegate.incoming

        override suspend fun send(payload: ByteArray) {
            calls += 1
            if (calls >= failFromCall) throw failure
            delegate.send(payload)
        }
    }

    private fun TestScope.connect(
        id: String = "guest",
        identity: DeviceIdentity = SoftwareDeviceIdentity,
        media: MediaInfo? = null,
        legacyGuestHello: Boolean = false,
        legacyHostHello: Boolean = false,
        failingGuestSend: Throwable? = null,
        beforeSend: (suspend () -> Unit)? = null,
    ): Pair<MessageSession, MessageSession> {
        val link = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val hostChannel = if (legacyGuestHello) StripV2Proof(link.a) else link.a
        val guestChannel = if (legacyHostHello) StripV2Proof(link.b) else link.b
        val hostSession = MessageSession(
            channel = if (beforeSend != null) {
                object : FrameChannel by hostChannel {
                    override suspend fun send(payload: ByteArray) {
                        beforeSend()
                        hostChannel.send(payload)
                    }
                }
            } else if (failingGuestSend != null) {
                FailingChannel(hostChannel).apply {
                    failure = failingGuestSend
                }
            } else {
                hostChannel
            },
            local = DeviceInfo(role = Role.HOST, name = "Host", id = "host"),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guestSession = MessageSession(
            channel = guestChannel,
            local = DeviceInfo(role = Role.GUEST, name = id, id = id, media = media),
            scope = backgroundScope,
            workDispatcher = dispatcher,
            identity = identity,
        )
        hostSession.start()
        guestSession.start()
        runCurrent()
        return hostSession to guestSession
    }

    private fun TestScope.transport(): SwitchableTransport = SwitchableTransport(backgroundScope).apply {
        configureLocal("host", "Host")
    }

    private fun TestScope.collect(transport: SwitchableTransport): MutableList<Message> {
        val received = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.incoming.collect { received += it }
        }
        return received
    }

    private fun sign(message: Message, roomId: String, identity: DeviceIdentity = SoftwareDeviceIdentity): Message {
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
    fun `slow peer queues chunks while fast peer progresses and a missed chunk stays failed`() = runTest {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var armed = false
        var slow = 0
        var fast = 0
        val host = transport()
        val (first, _) = connect("slow", beforeSend = {
            if (armed) {
                slow++
                if (slow == 1) gate.await()
                if (slow == 2) error("lost chunk")
            }
        })
        val (second, _) = connect("fast", beforeSend = { if (armed) fast++ })
        assertTrue(host.attachHostPeer(first))
        assertTrue(host.attachHostPeer(second))
        runCurrent()
        armed = true
        launch { host.send(ChatMessageWire(id = "p", text = "", sentAtMillis = 1L, senderId = "host", imageChunks = 2)) }
        runCurrent()
        launch { host.send(ChatImageChunk("p", 0, 2, "AAAA", senderId = "host")) }
        runCurrent()
        // Header, chunk and the ordered transport-receipt Ping.
        assertEquals(3, fast)
        assertEquals(1, slow)
        gate.complete(Unit)
        runCurrent()
        host.send(ChatImageChunk("p", 1, 2, "BBBB", senderId = "host"))
        assertEquals(4, slow)
        assertEquals(setOf("fast"), host.deliveryResult.value?.deliveredPeerIds)
        assertEquals(setOf("slow"), host.deliveryResult.value?.failedPeerIds)
    }

    @Test
    fun `host admits only mutually compatible guest domains until the room empties`() = runTest {
        for (legacyFirst in listOf(true, false)) {
            val host = transport()
            val first = connect("first", legacyGuestHello = legacyFirst).first
            val second = connect("second", legacyGuestHello = !legacyFirst).first
            val third = connect("third", legacyGuestHello = legacyFirst).first
            assertTrue(host.attachHostPeer(first))
            assertFalse(host.attachHostPeer(second))
            assertTrue(host.attachHostPeer(third))
            assertEquals(listOf("host", "first", "third"), host.participants.value.map { it.id })
            host.remove(first)
            assertFalse(host.attachHostPeer(second))
            host.remove(third)
            assertTrue(host.attachHostPeer(second))
        }
    }

    @Test
    fun `attachHostPeer rejects blank local and conflicting identities`() = runTest {
        val transport = transport()
        val (blankHost, _) = connect(id = " ")
        val (localIdHost, _) = connect(id = "host")
        val (firstHost, _) = connect("first", identity = SoftwareDeviceIdentity)
        val (sameIdOtherKey, _) = connect("first", identity = EphemeralIdentity())
        assertTrue(transport.attachHostPeer(firstHost))

        assertFalse(transport.attachHostPeer(blankHost))
        assertFalse(transport.attachHostPeer(localIdHost))
        assertFalse(transport.attachHostPeer(sameIdOtherKey))

        assertEquals(listOf("host", "first"), transport.participants.value.map { it.id })
    }

    @Test
    fun `attachHostPeer replaces stale session from the same installation`() = runTest {
        val transport = transport()
        val (oldHost, _) = connect("first")
        val (newHost, _) = connect("first")

        assertTrue(transport.attachHostPeer(oldHost))
        assertTrue(transport.attachHostPeer(newHost))

        assertEquals(1, transport.activePeerJobCountForTest())
        assertEquals(listOf("host", "first"), transport.participants.value.map { it.id })
    }

    @Test
    fun `remove and detach ignore unknown sessions and detach clears last guest state`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val (otherHost, _) = connect("other")
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        guest.attach(guestSession)
        hostSession.send(Welcome(deviceName = "Host"))
        hostSession.send(
            RoomParticipants(
                listOf(
                    Participant("host", "Host", isHost = true),
                    Participant("guest", "Guest", isHost = false),
                ),
            ),
        )
        runCurrent()
        guest.setLocalReady(true)
        runCurrent()

        guest.detach(otherHost)
        guest.remove(otherHost)
        assertEquals(
            listOf(
                Participant("host", "Host", isHost = true),
                Participant("guest", "Guest", isHost = false, ready = true),
            ),
            guest.participants.value,
        )

        guest.detach(guestSession)
        guest.detach(guestSession)
        assertTrue(guest.participants.value.isEmpty())
        assertNull(guest.mediaForPeer("guest"))
        assertEquals(0, guest.activePeerJobCountForTest())
    }

    @Test
    fun `setLocalReady publishes host roster and forwards guest ready state to host`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        val (secondHost, _) = connect("second")
        val host = transport()
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("first", "First") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        guest.attach(firstGuest)
        runCurrent()

        host.setLocalReady(true)
        runCurrent()
        assertTrue(host.participants.value.first { it.id == "host" }.ready)
        assertEquals(listOf("host", "first", "second"), host.participants.value.map { it.id })

        guest.setLocalReady(false)
        runCurrent()
        assertFalse(host.participants.value.first { it.id == "first" }.ready)
    }

    @Test
    fun `guest accepts roster and legacy unsigned media update from compat host`() = runTest {
        val (hostSession, guestSession) = connect("host", legacyHostHello = true)
        assertTrue(guestSession.peerUsesLegacySigningDomain)
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        val received = collect(guest)
        guest.attach(guestSession)
        runCurrent()

        val roster = listOf(
            Participant(id = "host", name = "Host", isHost = true),
            Participant(id = "guest", name = "Guest", isHost = false),
        )
        hostSession.send(Welcome(deviceName = "Host"))
        hostSession.send(RoomParticipants(roster))
        runCurrent()
        assertEquals(roster, guest.participants.value)

        val media = MediaInfo(name = "movie.mp4", sizeBytes = 10, sha256 = "hash")
        hostSession.send(MediaUpdate(media = media, requestAnchor = false, senderId = "forged"))
        runCurrent()

        val accepted = received.filterIsInstance<MediaUpdate>().single()
        assertEquals("host", accepted.senderId)
        assertEquals(SoftwareDeviceIdentity.publicKeyBase64(), accepted.senderKey)
        assertEquals(media, guestSession.peer.value?.media)
    }

    @Test
    fun `guest rejects unsigned media update and forged host chat frame`() = runTest {
        val (hostSession, guestSession) = connect("host")
        assertFalse(hostSession.peerUsesLegacySigningDomain)
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        val received = collect(guest)
        guest.attach(guestSession)
        runCurrent()

        hostSession.send(MediaUpdate(media = MediaInfo(name = "fake.mp4"), senderId = "host"))
        hostSession.send(ChatMessageWire(id = "forged", text = "hi", sentAtMillis = 1L, senderId = "host"))
        hostSession.send(
            sign(
                ChatMessageWire(id = "signed", text = "hi", sentAtMillis = 1L, senderId = "host"),
                "wrong-room",
            ),
        )
        runCurrent()

        assertTrue(received.none { it is MediaUpdate })
        assertTrue(received.none { it is ChatMessageWire })
    }

    @Test
    fun `guest accepts host message signed in configured 256 bit domain`() = runTest {
        val domain = "ab".repeat(32)
        val (hostSession, guestSession) = connect("host")
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        val received = collect(guest)
        guest.setRoomBinding("room-a", domain)
        guest.attach(guestSession)
        runCurrent()

        hostSession.send(sign(ChatMessageWire(id = "m1", text = "ok", sentAtMillis = 1L, senderId = "host"), domain))
        runCurrent()
        assertEquals(listOf("m1"), received.filterIsInstance<ChatMessageWire>().map { it.id })
    }

    @Test
    fun `host rejects unsigned signed-frame types from guests and relays valid ones`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        val (secondHost, secondGuest) = connect("second")
        val host = transport()
        val second = SwitchableTransport(backgroundScope).apply { configureLocal("second", "Second") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        second.attach(secondGuest)
        runCurrent()

        val hostIncoming = collect(host)
        val relayed = collect(second)
        val wrongKey = EphemeralIdentity()

        val unsigned = listOf<Message>(
            ChatEdit(id = "m1", text = "edit", senderId = "first"),
            ChatDelete(id = "m1", senderId = "first"),
            Reaction(messageId = "m1", emoji = "👍", senderId = "first"),
            ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AA", senderId = "first"),
            PlaybackCommand(PlaybackAction.SEEK, 1_000L, senderId = "first"),
        )
        unsigned.forEach { firstGuest.send(it) }
        firstGuest.send(sign(ChatEdit(id = "m2", text = "real", senderId = "first"), "", wrongKey))
        runCurrent()
        assertTrue(hostIncoming.isEmpty())
        assertTrue(relayed.isEmpty())

        firstGuest.send(sign(ChatEdit(id = "m3", text = "valid", senderId = "first"), ""))
        firstGuest.send(sign(ChatDelete(id = "m3", senderId = "first"), ""))
        firstGuest.send(sign(Reaction(messageId = "m3", emoji = "👍", senderId = "first"), ""))
        firstGuest.send(sign(ChatImageChunk(messageId = "m3", index = 0, total = 1, data = "AA", senderId = "first"), ""))
        firstGuest.send(sign(PlaybackCommand(PlaybackAction.SEEK, 2_000L, senderId = "first"), ""))
        runCurrent()

        assertEquals("m3", hostIncoming.filterIsInstance<ChatEdit>().single().id)
        assertEquals("m3", hostIncoming.filterIsInstance<ChatDelete>().single().id)
        assertEquals("m3", hostIncoming.filterIsInstance<Reaction>().single().messageId)
        assertEquals("m3", hostIncoming.filterIsInstance<ChatImageChunk>().single().messageId)
        assertEquals(2_000L, hostIncoming.filterIsInstance<PlaybackCommand>().single().positionMs)
        assertTrue(relayed.any { it is ChatEdit && it.id == "m3" })
        assertTrue(relayed.any { it is ChatDelete && it.id == "m3" })
        assertTrue(relayed.any { it is Reaction && it.messageId == "m3" })
        assertTrue(relayed.any { it is ChatImageChunk && it.messageId == "m3" })
        assertTrue(relayed.none { it is PlaybackCommand })
    }

    @Test
    fun `host relays typing and ignores guest system and anchor frames`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        val (secondHost, secondGuest) = connect("second")
        val host = transport()
        val second = SwitchableTransport(backgroundScope).apply { configureLocal("second", "Second") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        second.attach(secondGuest)
        val hostIncoming = collect(host)
        runCurrent()

        firstGuest.send(Typing(active = true, senderId = "forged", senderName = "Forged"))
        firstGuest.send(SystemEvent(SystemEventKind.Join, "Forged"))
        firstGuest.send(PlaybackAnchorMessage(1L, 2L, true))
        firstGuest.send(RoomParticipants(emptyList()))
        runCurrent()

        val typing = hostIncoming.filterIsInstance<Typing>().single()
        assertEquals("first", typing.senderId)
        assertEquals("first", typing.senderName)
        assertTrue(hostIncoming.none { it is SystemEvent })
        assertTrue(hostIncoming.none { it is PlaybackAnchorMessage })
    }

    @Test
    fun `temporary relay failure keeps the origin reader active and chat relay resumes`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        var failNextRelay = false
        val (secondHost, secondGuest) = connect(
            "second",
            beforeSend = {
                if (failNextRelay) {
                    failNextRelay = false
                    error("relay failure")
                }
            },
        )
        val host = transport()
        val second = SwitchableTransport(backgroundScope).apply { configureLocal("second", "Second") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        second.attach(secondGuest)
        val hostIncoming = collect(host)
        val relayed = collect(second)
        runCurrent()

        failNextRelay = true
        firstGuest.send(Typing(active = true, senderId = "forged", senderName = "Forged"))
        runCurrent()
        assertEquals(listOf(true), hostIncoming.filterIsInstance<Typing>().map { it.active })
        assertEquals(setOf("second"), host.deliveryIssue.value?.failedPeerIds)
        assertEquals("Typing", host.deliveryIssue.value?.messageType)

        firstGuest.send(Typing(active = false, senderId = "forged", senderName = "Forged"))
        firstGuest.send(sign(ChatMessageWire(id = "after-relay", text = "still received", sentAtMillis = 1L, senderId = "first"), ""))
        runCurrent()

        assertEquals(listOf(true, false), hostIncoming.filterIsInstance<Typing>().map { it.active })
        assertEquals(listOf("after-relay"), hostIncoming.filterIsInstance<ChatMessageWire>().map { it.id })
        assertEquals(listOf(false), relayed.filterIsInstance<Typing>().map { it.active })
        assertEquals(listOf("after-relay"), relayed.filterIsInstance<ChatMessageWire>().map { it.id })
        assertEquals(2, host.activePeerJobCountForTest())
        assertEquals(setOf("second"), host.deliveryResult.value?.deliveredPeerIds)
        assertTrue(host.deliveryResult.value?.failedPeerIds.isNullOrEmpty())
    }

    @Test
    fun `host accepts legacy unsigned media update from compat peer`() = runTest {
        val (hostSession, guestSession) = connect("guest", legacyGuestHello = true)
        assertTrue(hostSession.peerUsesLegacySigningDomain)
        val host = transport()
        assertTrue(host.attachHostPeer(hostSession))
        runCurrent()

        val media = MediaInfo(name = "legacy.mp4", sizeBytes = 42, sha256 = "sha")
        guestSession.send(MediaUpdate(media = media, senderId = "guest"))
        runCurrent()

        assertEquals(media, host.mediaForPeer("guest"))
        assertEquals(media, hostSession.peer.value?.media)
    }

    @Test
    fun `host validates and applies latest media update received before transport attach`() = runTest {
        val identity = EphemeralIdentity()
        val (hostSession, guestSession) = connect("guest", identity = identity)
        val host = transport().apply { setRoomBinding("room-a", "room-a") }
        val media = MediaInfo(name = "early-film.mp4", sizeBytes = 42, sha256 = "early-sha")
        guestSession.send(MediaUpdate(media = MediaInfo(name = "forged.mp4"), senderId = "guest"))
        guestSession.send(
            sign(MediaUpdate(media = media, requestAnchor = false, senderId = "guest"), "room-a", identity),
        )
        runCurrent()

        assertNull(hostSession.peer.value?.media)
        assertTrue(host.attachHostPeer(hostSession))
        runCurrent()

        assertEquals(media, host.mediaForPeer("guest"))
        assertEquals(media, hostSession.peer.value?.media)
    }

    @Test
    fun `mediaForPeer and peerInfo expose live session state`() = runTest {
        val initial = MediaInfo(name = "initial.mp4", sizeBytes = 1, sha256 = "one")
        val (hostSession, _) = connect("guest", media = initial)
        val host = transport()
        assertTrue(host.attachHostPeer(hostSession))

        assertNull(host.mediaForPeer("unknown"))
        assertNull(host.peerInfo("unknown"))
        assertEquals(initial, host.mediaForPeer("guest"))
        assertNotNull(host.peerInfo("guest"))
        assertEquals("guest", host.peerInfo("guest")?.id)
    }

    @Test
    fun `sendToPeers reports partial delivery failure without failing the send`() = runTest {
        val (goodHost, _) = connect("good")
        val (badHost, _) = connect("bad", failingGuestSend = IllegalStateException("broken pipe"))
        val host = transport()
        assertTrue(host.attachHostPeer(goodHost))
        assertTrue(host.attachHostPeer(badHost))
        runCurrent()

        host.send(ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1L, senderId = "host"))
        runCurrent()

        assertEquals(setOf("good"), host.deliveryResult.value?.deliveredPeerIds)
        assertEquals(setOf("bad"), host.deliveryResult.value?.failedPeerIds)
        assertEquals(setOf("bad"), host.deliveryIssue.value?.failedPeerIds)
        assertEquals("ChatMessageWire", host.deliveryIssue.value?.messageType)
    }

    @Test
    fun `sendToPeer only sends to the exact original peer identity`() = runTest {
        val (firstHost, firstGuest) = connect("first", identity = EphemeralIdentity())
        val (secondHost, secondGuest) = connect("second", identity = EphemeralIdentity())
        val host = transport()
        val firstReceived = mutableListOf<Message>()
        val secondReceived = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            firstGuest.messages.collect { firstReceived += it }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            secondGuest.messages.collect { secondReceived += it }
        }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        runCurrent()

        val originalPeer = requireNotNull(host.peerInfo("first"))
        host.sendToPeer(ChatDelete(id = "message-1", senderId = "host"), "${originalPeer.id}|${originalPeer.signingKey}")
        runCurrent()

        assertEquals(listOf("message-1"), firstReceived.filterIsInstance<ChatDelete>().map { it.id })
        assertTrue(secondReceived.none { it is ChatDelete })
        try {
            host.sendToPeer(ChatDelete(id = "message-2", senderId = "host"), "first|replacement-key")
            fail("expected the replaced peer identity to be rejected")
        } catch (_: IllegalStateException) {
            // A reconnect by another installation must not receive the old delete.
        }
        assertTrue(secondReceived.none { it is ChatDelete })
    }

    @Test
    fun `sendToPeers throws when every peer fails`() = runTest {
        val (badHost, _) = connect("bad", failingGuestSend = IllegalStateException("broken pipe"))
        val host = transport()
        assertTrue(host.attachHostPeer(badHost))
        runCurrent()

        try {
            host.send(ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1L, senderId = "host"))
            fail("expected delivery failure")
        } catch (error: IllegalStateException) {
            assertEquals("broken pipe", error.message)
        }
        runCurrent()
        assertEquals(emptySet<String>(), host.deliveryResult.value?.deliveredPeerIds)
        assertEquals(setOf("bad"), host.deliveryIssue.value?.failedPeerIds)
    }

    @Test
    fun `sendToPeers rethrows cancellation from a peer channel`() = runTest {
        val (badHost, _) = connect("bad", failingGuestSend = CancellationException("timed out"))
        val host = transport()
        assertTrue(host.attachHostPeer(badHost))
        runCurrent()

        try {
            host.send(ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1L, senderId = "host"))
            fail("expected cancellation")
        } catch (_: CancellationException) {
            // Cancellation must not be swallowed as a delivery issue.
        }
    }

    @Test
    fun `sendToPeers applies resigner when peer uses a different signing domain`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val host = transport()
        assertTrue(host.attachHostPeer(hostSession))
        runCurrent()
        var resignCalls = 0
        host.configureResigner { message, domain ->
            resignCalls += 1
            if (domain == "legacy-domain" && message is ChatMessageWire) {
                message.copy(text = "resigned")
            } else {
                null
            }
        }
        val delivered = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            guestSession.messages.collect { delivered += it }
        }
        host.setSigningRoomId("legacy-domain")
        runCurrent()

        host.send(ChatMessageWire(id = "m1", text = "original", sentAtMillis = 1L, senderId = "host"))
        runCurrent()

        assertEquals(1, resignCalls)
        assertEquals(listOf("resigned"), delivered.filterIsInstance<ChatMessageWire>().map { it.text })
    }

    @Test
    fun `broadcastSystem emits locally and sends system event to peers`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val host = transport()
        val received = collect(host)
        assertTrue(host.attachHostPeer(hostSession))
        runCurrent()

        host.broadcastSystem(SystemEventKind.Join, "Alice")
        runCurrent()

        assertEquals(1, received.filterIsInstance<SystemEvent>().size)
        assertEquals("Alice", received.filterIsInstance<SystemEvent>().single().actorName)
        assertEquals("host", host.participants.value.first().id)
    }

    @Test
    fun `publishParticipants is a no-op in guest mode and closeAll clears delivery state`() = runTest {
        val (hostSession, _) = connect("guest")
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        guest.attach(hostSession)
        guest.publishParticipants()
        runCurrent()
        assertTrue(guest.participants.value.isEmpty())

        val host = transport()
        assertTrue(host.attachHostPeer(hostSession))
        assertTrue(host.attachHostPeer(connect("second").first))
        runCurrent()
        assertTrue(host.participants.value.isNotEmpty())

        host.closeAll()
        runCurrent()
        assertTrue(host.participants.value.isEmpty())
        assertNull(host.deliveryIssue.value)
        assertNull(host.deliveryResult.value)
        assertEquals(0, host.activePeerJobCountForTest())
    }

    @Test
    fun `attachHostPeer with announce false publishes only on explicit publishParticipants`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val host = transport()
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        guest.attach(guestSession)
        hostSession.send(Welcome(deviceName = "Host"))
        runCurrent()

        assertTrue(host.attachHostPeer(hostSession, announce = false))
        runCurrent()
        assertTrue(guest.participants.value.isEmpty())

        host.publishParticipants()
        runCurrent()
        assertEquals(listOf("host", "guest"), guest.participants.value.map { it.id })
        assertEquals(listOf("host", "guest"), host.participants.value.map { it.id })
    }

    @Test
    fun `remove in guest mode does not publish participants`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        guest.attach(guestSession)
        val other = connect("other").first
        runCurrent()

        guest.remove(other)
        runCurrent()
        assertTrue(guest.participants.value.isEmpty())
        assertEquals(1, guest.activePeerJobCountForTest())
    }

    @Test
    fun `detach of one host peer republishes remaining roster`() = runTest {
        val (firstHost, _) = connect("first")
        val (secondHost, _) = connect("second")
        val host = transport()
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        runCurrent()

        host.detach(firstHost)
        runCurrent()

        assertEquals(listOf("host", "second"), host.participants.value.map { it.id })
    }

    @Test
    fun `mediaForPeer and peerInfo handle unknown and peerless sessions`() = runTest {
        val (hostSession, _) = connect("guest")
        val host = transport()
        assertTrue(host.attachHostPeer(hostSession))

        assertNull(host.mediaForPeer("missing"))
        val (pendingHost, _) = FakeLinkPair.create().let { link ->
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val hostSide = MessageSession(
                link.a,
                DeviceInfo(Role.HOST, "Host", id = "host"),
                backgroundScope,
                workDispatcher = dispatcher,
            )
            val guestSide = MessageSession(
                link.b,
                DeviceInfo(Role.GUEST, "Pending", id = "pending"),
                backgroundScope,
                workDispatcher = dispatcher,
            )
            hostSide.start()
            guestSide.start()
            hostSide to guestSide
        }
        runCurrent()
        assertTrue(host.attachHostPeer(pendingHost))
        assertNotNull(host.peerInfo("pending"))
        assertNull(host.mediaForPeer("pending"))
    }

    @Test
    fun `broadcastSystem accepts null actor name`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val host = transport()
        val guestReceived = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            guestSession.messages.collect { guestReceived += it }
        }
        assertTrue(host.attachHostPeer(hostSession))
        runCurrent()

        host.broadcastSystem(SystemEventKind.Leave, null)
        runCurrent()

        val event = guestReceived.filterIsInstance<SystemEvent>().single()
        assertNull(event.actorName)
    }

    @Test
    fun `setRoomId clears signing domain so signed frames are rejected`() = runTest {
        val domain = "cd".repeat(32)
        val (hostSession, guestSession) = connect("host")
        val guest = SwitchableTransport(backgroundScope).apply { configureLocal("guest", "Guest") }
        val received = collect(guest)
        guest.setRoomBinding("room-a", domain)
        guest.attach(guestSession)
        guest.setRoomId("room-a")
        runCurrent()

        hostSession.send(sign(ChatMessageWire(id = "wrong-domain", text = "hi", sentAtMillis = 1L, senderId = "host"), domain))
        runCurrent()

        assertTrue(received.none { it is ChatMessageWire })
    }

    @Test
    fun `send without attached peers fails with a connection error`() = runTest {
        val host = transport()
        try {
            host.send(ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1L))
            fail("expected no connection error")
        } catch (error: IllegalStateException) {
            assertTrue(error.message?.contains("Нет подключения") == true)
        }
    }
}
