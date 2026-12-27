package dev.trainchat.chat

import dev.trainchat.crypto.MessageSigner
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
import dev.trainchat.proto.Ping
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Role
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers every signing domain branch of [ChatMessageSigning.resign] and [SignedMessageVerifier]. */
@OptIn(ExperimentalCoroutinesApi::class)
class SigningAndVerifierCoverageTest {

    private val domain = "ab".repeat(32)
    private val legacyDomain = domain.take(8)
    private val localKey = SoftwareDeviceIdentity.publicKeyBase64()

    private fun signedFrames(): List<Message> = listOf(
        ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1_000L, senderId = "alice"),
        ChatEdit(id = "m1", text = "edited", senderId = "alice"),
        ChatDelete(id = "m1", senderId = "alice"),
        Reaction(messageId = "m1", emoji = "👍", senderId = "alice"),
        ChatImageChunk(messageId = "m1", index = 0, total = 1, data = "AAAA", senderId = "alice"),
        ChatAck(id = "m1", read = true, senderId = "alice", to = "bob"),
        PlaybackCommand(action = PlaybackAction.PLAY, positionMs = 1_000L, senderId = "alice"),
        MediaUpdate(media = MediaInfo(name = "movie.mp4", sizeBytes = 12L), senderId = "alice"),
    )

    private suspend fun ChatMessageSigning.signAll(frames: List<Message>): List<Message> = frames.map { frame ->
        when (frame) {
            is ChatMessageWire -> sign(frame)
            is ChatEdit -> sign(frame)
            is ChatDelete -> sign(frame)
            is Reaction -> sign(frame)
            is ChatImageChunk -> sign(frame)
            is ChatAck -> sign(frame)
            is PlaybackCommand -> sign(frame)
            is MediaUpdate -> sign(frame)
            else -> error("unexpected frame: $frame")
        }
    }

    private fun verifyWithDomain(domain: String, message: Message): Boolean = when (message) {
        is ChatMessageWire -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is ChatEdit -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is ChatDelete -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is Reaction -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is ChatImageChunk -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is ChatAck -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is PlaybackCommand -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        is MediaUpdate -> MessageSigner.verify(
            message.senderKey.orEmpty(),
            canonicalPayload(domain, message),
            message.signature,
        )
        else -> false
    }

    private fun foreignCopy(message: Message): Message = when (message) {
        is ChatMessageWire -> message.copy(senderKey = "foreign-key")
        is ChatEdit -> message.copy(senderKey = "foreign-key")
        is ChatDelete -> message.copy(senderKey = "foreign-key")
        is Reaction -> message.copy(senderKey = "foreign-key")
        is ChatImageChunk -> message.copy(senderKey = "foreign-key")
        is ChatAck -> message.copy(senderKey = "foreign-key")
        is PlaybackCommand -> message.copy(senderKey = "foreign-key")
        is MediaUpdate -> message.copy(senderKey = "foreign-key")
        else -> error("unexpected frame: $message")
    }

    private fun signing() = ChatMessageSigning(
        identity = SoftwareDeviceIdentity,
        signingDispatcher = UnconfinedTestDispatcher(),
    ) { domain }

    @Test
    fun `resign re-signs every signed frame type for the legacy domain`() = runTest {
        val signer = signing()
        val signed = signer.signAll(signedFrames())

        val resigned = signed.map { signer.resign(it, legacyDomain) }
        assertEquals(signed.size, resigned.size)
        resigned.forEach { frame ->
            assertTrue("legacy domain signature must verify: $frame", verifyWithDomain(legacyDomain, frame!!))
            assertFalse("default domain must reject legacy signature: $frame", verifyWithDomain(domain, frame))
        }
    }

    @Test
    fun `resign refuses foreign authorship for every signed frame type`() = runTest {
        val signer = signing()
        val signed = signer.signAll(signedFrames())

        signed.forEach { frame ->
            assertNull("foreign frame must not be re-signed: $frame", signer.resign(foreignCopy(frame), legacyDomain))
        }
    }

    @Test
    fun `resign skips default blank target and unsigned frame types`() = runTest {
        val signer = signing()
        val signed = signer.sign(ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1_000L, senderId = "alice"))

        assertNull(signer.resign(signed, domain))
        assertNull(signer.resign(signed, "  "))
        assertNull(signer.resign(Ping(nonce = 1L, sentAtNanos = 2L), legacyDomain))
    }

    @Test
    fun `verifyFromPeer accepts only correctly signed frames from the pinned peer`() {
        val verifier = SignedMessageVerifier()
        val peerInfo = DeviceInfo(role = Role.GUEST, name = "Alice", id = "alice", signingKey = localKey)
        val channel = object : dev.trainchat.transport.FrameChannel {
            override val incoming: kotlinx.coroutines.flow.Flow<ByteArray> = kotlinx.coroutines.flow.emptyFlow()
            override suspend fun send(payload: ByteArray) = Unit
        }
        val sessionScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        try {
            val peer = TransportPeer(
                session = dev.trainchat.proto.MessageSession(channel, peerInfo, sessionScope),
                info = peerInfo,
            )
            val wire = ChatMessageWire(
                id = "m1",
                text = "hello",
                sentAtMillis = 1_000L,
                senderId = "alice",
                senderKey = localKey,
                signature = SoftwareDeviceIdentity.sign(
                    canonicalPayload(
                        domain,
                        ChatMessageWire(
                            id = "m1",
                            text = "hello",
                            sentAtMillis = 1_000L,
                            senderId = "alice",
                        ),
                    ),
                ),
            )

            assertFalse(verifier.verifyFromPeer(peer, Ping(1L, 2L), domain))
            assertFalse(verifier.verifyFromPeer(peer, wire.copy(signature = null), domain))
            assertFalse(verifier.verifyFromPeer(peer, wire.copy(signature = "  "), domain))
            assertFalse(verifier.verifyFromPeer(peer.copy(info = peerInfo.copy(signingKey = "")), wire, domain))
            assertFalse(verifier.verifyFromPeer(peer, wire.copy(senderId = "bob"), domain))
            assertFalse(verifier.verifyFromPeer(peer, wire.copy(senderKey = "other-key"), domain))
            assertFalse(verifier.verifyFromPeer(peer, wire, legacyDomain))
            assertTrue(verifier.verifyFromPeer(peer, wire, domain))
        } finally {
            sessionScope.cancel()
        }
    }

    @Test
    fun `verifyFromHost rejects unsigned malformed and bad-signature frames`() {
        val verifier = SignedMessageVerifier()
        val host = DeviceInfo(role = Role.HOST, name = "Host", id = "host", signingKey = localKey)
        val wire = ChatMessageWire(
            id = "m1",
            text = "hello",
            sentAtMillis = 1_000L,
            senderId = "guest",
            senderKey = localKey,
        )
        val signed = wire.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(domain, wire)))

        val ping = Ping(1L, 2L)
        assertSame("unsigned non-signable frames pass through host verification", ping, verifier.verifyFromHost(ping, domain, host))
        assertNull(verifier.verifyFromHost(PlaybackCommand(PlaybackAction.PLAY, 0L), domain, host))
        assertNull(verifier.verifyFromHost(signed.copy(signature = null), domain, host))
        assertNull(verifier.verifyFromHost(signed.copy(senderId = " "), domain, host))
        assertNull(verifier.verifyFromHost(signed.copy(senderKey = " "), domain, host))
        assertNull(verifier.verifyFromHost(signed, legacyDomain, host))
        assertSame(signed, verifier.verifyFromHost(signed, domain, host))
    }

    @Test
    fun `verifyFromHost accepts legacy fallback only for relayed guests`() {
        val verifier = SignedMessageVerifier()
        val host = DeviceInfo(role = Role.HOST, name = "Host", id = "host", signingKey = localKey)
        val wire = ChatMessageWire(
            id = "m1",
            text = "hello",
            sentAtMillis = 1_000L,
            senderId = "guest",
            senderKey = localKey,
        )
        val legacySigned = wire.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(legacyDomain, wire)))

        assertSame(legacySigned, verifier.verifyFromHost(legacySigned, domain, host, fallbackRoomId = legacyDomain))
        assertNull(verifier.verifyFromHost(legacySigned, domain, host))
    }

    @Test
    fun `verifyFromHost enforces host key pinning and session reset`() {
        val verifier = SignedMessageVerifier()
        val host = DeviceInfo(role = Role.HOST, name = "Host", id = "host", signingKey = localKey)
        val hostWire = ChatMessageWire(
            id = "m1",
            text = "hello",
            sentAtMillis = 1_000L,
            senderId = "host",
            senderKey = localKey,
        )
        val signed = hostWire.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(domain, hostWire)))

        assertNull(
            "host frame with mismatched key is rejected",
            verifier.verifyFromHost(signed.copy(senderKey = "wrong-key"), domain, host),
        )
        assertSame(signed, verifier.verifyFromHost(signed, domain, host))

        val otherKeys = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
        val otherKey = Base64.getEncoder().encodeToString(otherKeys.public.encoded)
        fun signOther(data: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
            initSign(otherKeys.private)
            update(data)
            Base64.getEncoder().encodeToString(sign())
        }
        val guestA = ChatMessageWire(
            id = "m2",
            text = "hi",
            sentAtMillis = 1_000L,
            senderId = "guest",
            senderKey = localKey,
        )
        val signedGuestA = guestA.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(domain, guestA)))
        val guestB = guestA.copy(senderKey = otherKey)
        val signedGuestB = guestB.copy(signature = signOther(canonicalPayload(domain, guestB)))

        assertSame(signedGuestA, verifier.verifyFromHost(signedGuestA, domain, host))
        assertNull(
            "pinned key cannot change within a session",
            verifier.verifyFromHost(signedGuestB, domain, host),
        )
        verifier.clearSession()
        assertSame(signed, verifier.verifyFromHost(signed, domain, host))
        assertSame(signedGuestB, verifier.verifyFromHost(signedGuestB, domain, host))
    }

    @Test
    fun `verifyFromHost does not apply legacy fallback to host authored frames`() {
        val verifier = SignedMessageVerifier()
        val host = DeviceInfo(role = Role.HOST, name = "Host", id = "host", signingKey = localKey)
        val hostWire = ChatMessageWire(
            id = "m1",
            text = "hello",
            sentAtMillis = 1_000L,
            senderId = "host",
            senderKey = localKey,
        )
        val legacySigned = hostWire.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(legacyDomain, hostWire)))

        assertTrue(verifyWithDomain(legacyDomain, legacySigned))
        assertNull(verifier.verifyFromHost(legacySigned, domain, host, fallbackRoomId = legacyDomain))
    }

    @Test
    fun legacyOptionalFieldsUseTheSameWireRepresentationAsEmptyValues() {
        val edit = ChatEdit(id = "m", text = "updated")
        val deletion = ChatDelete(id = "m")
        val reaction = Reaction(messageId = "m", emoji = "👍")
        val chunk = ChatImageChunk(messageId = "m", index = 0, total = 1, data = "AAAA")
        val ack = ChatAck(id = "m")
        val cleared = MediaUpdate()
        assertTrue(canonicalPayload(domain, edit).contentEquals(canonicalPayload(domain, edit.copy(senderId = ""))))
        assertTrue(canonicalPayload(domain, deletion).contentEquals(canonicalPayload(domain, deletion.copy(senderId = ""))))
        assertTrue(canonicalPayload(domain, reaction).contentEquals(canonicalPayload(domain, reaction.copy(senderId = ""))))
        assertTrue(canonicalPayload(domain, chunk).contentEquals(canonicalPayload(domain, chunk.copy(senderId = ""))))
        assertTrue(canonicalPayload(domain, ack).contentEquals(canonicalPayload(domain, ack.copy(senderId = "", to = ""))))
        assertTrue(canonicalPayload(domain, cleared).contentEquals(canonicalPayload(domain, cleared.copy(senderId = ""))))
        assertFalse(canonicalPayload(domain, cleared).contentEquals(canonicalPayload(domain, cleared.copy(requestAnchor = true))))
    }
}
