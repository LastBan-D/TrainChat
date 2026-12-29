package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Role
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.FakeLinkPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SwitchableTransportTest {
    @Test
    fun `host accepts and relays only chat from the verified participant`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        val (secondHost, secondGuest) = connect("second")
        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host", "Host") }
        val second = SwitchableTransport(backgroundScope).apply { configureLocal("second", "Second") }
        assertTrue(secondHost.peer.value != null)
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        second.attach(secondGuest)

        val hostMessages = collectChat(host)
        val relayed = collectChat(second)
        firstGuest.send(signed("changed-id", "second", SoftwareDeviceIdentity))
        firstGuest.send(signed("changed-key", "first", EphemeralIdentity()))
        firstGuest.send(signed("valid", "first", SoftwareDeviceIdentity))
        runCurrent()

        assertEquals(listOf("valid"), hostMessages.map { it.id })
        assertEquals(listOf("valid"), relayed.map { it.id })
        assertEquals(listOf("host", "first", "second"), host.participants.value.map { it.id })
    }

    @Test
    fun `guest pins the observed identity until a new session is attached`() = runTest {
        val (hostSession, guestSession) = connect("guest")
        val guest = SwitchableTransport(backgroundScope).apply { attach(guestSession) }
        val messages = collectChat(guest)
        val otherKey = EphemeralIdentity()

        hostSession.send(signed("original", "author", SoftwareDeviceIdentity))
        hostSession.send(signed("other-key", "author", otherKey))
        runCurrent()
        assertEquals(listOf("original"), messages.map { it.id })

        val (newHost, newGuest) = connect("guest")
        guest.attach(newGuest)
        guest.detach(guestSession)
        newHost.send(signed("new-session", "author", otherKey))
        runCurrent()
        assertEquals(listOf("original", "new-session"), messages.map { it.id })
    }

    @Test
    fun `host publishes roster and ignores late removal of an old session`() = runTest {
        val (firstHost, _) = connect("first")
        val (secondHost, _) = connect("second")
        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host", "Host") }

        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        runCurrent()
        assertEquals(
            "состав комнаты после двух подключений",
            listOf("host", "first", "second"),
            host.participants.value.map { it.id },
        )

        host.remove(firstHost)
        runCurrent()
        assertEquals(
            "удаление старой сессии обновляет состав",
            listOf("host", "second"),
            host.participants.value.map { it.id },
        )

        // Поздний finally уже снятой попытки не должен трогать новую сессию.
        host.remove(firstHost)
        runCurrent()
        assertEquals(
            "позднее удаление старой сессии не снимает текущую",
            listOf("host", "second"),
            host.participants.value.map { it.id },
        )
    }

    @Test
    fun `paired room rejects a different guest until closed and accepts the original guest again`() = runTest {
        val host = SwitchableTransport(backgroundScope, pairedRoom = true).apply { configureLocal("host", "Host") }
        val (first, _) = connect("first")
        val (other, _) = connect("other")
        val (returning, _) = connect("first")
        assertTrue(host.attachHostPeer(first))
        assertEquals(dev.trainchat.proto.CloseReason.JoinRejected, host.tryAttachHostPeer(other, announce = false))
        host.remove(first)
        assertEquals(dev.trainchat.proto.CloseReason.JoinRejected, host.tryAttachHostPeer(other, announce = false))
        assertTrue(host.attachHostPeer(returning))
        host.closeAll()
        assertTrue(host.attachHostPeer(other))
    }

    @Test
    fun `host resolves media for the authenticated sender among multiple guests`() = runTest {
        val firstMedia = MediaInfo(name = "first.mp4", sizeBytes = 10, sha256 = "first-hash")
        val secondMedia = MediaInfo(name = "second.mp4", sizeBytes = 20, sha256 = "second-hash")
        val (firstHost, _) = connect("first", firstMedia)
        val (secondHost, _) = connect("second", secondMedia)
        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host", "Host") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))

        assertEquals(firstMedia, host.mediaForPeer("first"))
        assertEquals(secondMedia, host.mediaForPeer("second"))
    }

    @Test
    fun `authenticated peer media update can request a fresh anchor`() = runTest {
        val media = MediaInfo(name = "movie.mp4", sizeBytes = 10, sha256 = "hash")
        val (hostSession, guestSession) = connect("guest", media)
        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host", "Host") }
        assertTrue(host.attachHostPeer(hostSession))
        val requests = mutableListOf<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            host.anchorRequests.collect { requests += it }
        }

        guestSession.send(signedMediaUpdate(media, requestAnchor = false))
        runCurrent()
        assertTrue(requests.isEmpty())
        // Unsigned media updates are rejected: only the authenticated peer may claim media.
        guestSession.send(MediaUpdate(media = media, requestAnchor = true, senderId = "guest"))
        runCurrent()
        assertTrue(requests.isEmpty())
        guestSession.send(signedMediaUpdate(media, requestAnchor = true))
        runCurrent()
        assertEquals(1, requests.size)
        assertEquals(media, host.mediaForPeer("guest"))
    }

    @Test
    fun `unsigned media update and welcome from guest do not change peer media`() = runTest {
        val initial = MediaInfo(name = "initial.mp4", sizeBytes = 10, sha256 = "initial-hash")
        val fake = MediaInfo(name = "fake.mp4", sizeBytes = 99, sha256 = "fake-hash")
        val (hostSession, guestSession) = connect("guest", initial)
        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host", "Host") }
        assertTrue(host.attachHostPeer(hostSession))
        assertEquals(initial, hostSession.peer.value?.media)

        guestSession.send(Welcome(deviceName = "Fake", media = fake))
        guestSession.send(MediaUpdate(media = fake, requestAnchor = false, senderId = "guest"))
        guestSession.send(MediaUpdate(media = fake, requestAnchor = true, senderId = "guest"))
        runCurrent()

        assertEquals("Welcome гостя на хосте игнорируется", "guest", hostSession.peer.value?.name)
        assertEquals("неподписанный MediaUpdate не меняет медиа сессии", initial, hostSession.peer.value?.media)
        assertEquals(initial, host.mediaForPeer("guest"))

        guestSession.send(signedMediaUpdate(fake, requestAnchor = false))
        runCurrent()
        assertEquals("подписанный MediaUpdate обновляет медиа", fake, hostSession.peer.value?.media)
        assertEquals(fake, host.mediaForPeer("guest"))
    }

    @Test
    fun `host accepts only signed playback commands and acks from the verified participant`() = runTest {
        val (firstHost, firstGuest) = connect("first")
        val (secondHost, secondGuest) = connect("second")
        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host", "Host") }
        val second = SwitchableTransport(backgroundScope).apply { configureLocal("second", "Second") }
        assertTrue(host.attachHostPeer(firstHost))
        assertTrue(host.attachHostPeer(secondHost))
        second.attach(secondGuest)

        val received = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            host.incoming.collect { received += it }
        }
        val relayed = mutableListOf<Message>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            second.incoming.collect { relayed += it }
        }

        val unsignedCommand = PlaybackCommand(PlaybackAction.SEEK, 1_000, senderId = "first")
        val wrongKeyCommand = unsignedCommand.copy(
            senderKey = EphemeralIdentity().publicKeyBase64(),
        ).let { it.copy(signature = EphemeralIdentity().sign(canonicalPayload("", it))) }
        val validCommand = PlaybackCommand(
            action = PlaybackAction.SEEK,
            positionMs = 2_000,
            senderId = "first",
            senderKey = SoftwareDeviceIdentity.publicKeyBase64(),
        ).let { it.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload("", it))) }

        val unsignedAck = ChatAck(id = "m1", read = true, senderId = "first", to = "host")
        val validAck = ChatAck(
            id = "m2",
            read = true,
            senderId = "first",
            to = "host",
            senderKey = SoftwareDeviceIdentity.publicKeyBase64(),
        ).let { it.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload("", it))) }

        firstGuest.send(unsignedCommand)
        firstGuest.send(wrongKeyCommand)
        firstGuest.send(unsignedAck)
        firstGuest.send(validCommand)
        firstGuest.send(validAck)
        runCurrent()

        val commands = received.filterIsInstance<PlaybackCommand>()
        val acks = received.filterIsInstance<ChatAck>()
        assertEquals(listOf(2_000L), commands.map { it.positionMs })
        assertEquals(listOf("m2"), acks.map { it.id })
        assertEquals("first", acks.single().senderId)
        // Команды гостя не ретранслируются другим гостям.
        assertTrue(relayed.none { it is PlaybackCommand })
    }

    private fun TestScope.connect(id: String, media: MediaInfo? = null): Pair<MessageSession, MessageSession> {
        val link = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val host = MessageSession(link.a, DeviceInfo(Role.HOST, "Host", id = "host"), backgroundScope, workDispatcher = dispatcher)
        val guest = MessageSession(
            link.b,
            DeviceInfo(Role.GUEST, id, media = media, id = id),
            backgroundScope,
            workDispatcher = dispatcher,
        )
        host.start()
        guest.start()
        runCurrent()
        return host to guest
    }

    private fun TestScope.collectChat(transport: SwitchableTransport): List<ChatMessageWire> {
        val messages = mutableListOf<ChatMessageWire>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            transport.incoming.collect { if (it is ChatMessageWire) messages += it }
        }
        return messages
    }

    private fun signedMediaUpdate(media: MediaInfo, requestAnchor: Boolean): MediaUpdate {
        val update = MediaUpdate(
            media = media,
            requestAnchor = requestAnchor,
            senderId = "guest",
            senderKey = SoftwareDeviceIdentity.publicKeyBase64(),
        )
        return update.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload("", update)))
    }

    private fun signed(id: String, author: String, identity: DeviceIdentity): ChatMessageWire {
        val wire = ChatMessageWire(
            id = id,
            text = "test",
            sentAtMillis = 1L,
            senderId = author,
            senderKey = identity.publicKeyBase64(),
        )
        return wire.copy(signature = identity.sign(canonicalPayload("", wire)))
    }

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
}
