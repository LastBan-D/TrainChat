package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.MessageSigner
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Исходящие сообщения несут подпись установки, проверяемую по полям. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatSigningTest {

    @Before
    fun installMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun restoreMain() {
        Dispatchers.resetMain()
    }

    private class RecordingTransport :
        RoomTransport,
        PeerTargetedRoomTransport {
        val sent = mutableListOf<Message>()
        override val incoming = MutableSharedFlow<Message>()
        override suspend fun send(message: Message) {
            sent += message
        }

        override suspend fun sendToPeer(message: Message, recipientKey: String) {
            send(message)
        }
    }

    private fun TestScope.repo(transport: RoomTransport) = ChatRepository(
        transport = transport,
        scope = backgroundScope,
        clock = { 1_000L },
        newId = { "m1" },
        store = PagedMemoryStore(),
        localId = "alice",
        localName = "Alice",
        imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        storageDispatcher = UnconfinedTestDispatcher(testScheduler),
        imageValidator = { true },
        isConnected = { true },
        currentPeerKey = { "guest|peer-key" },
    )

    @Test
    fun `outgoing chat is signed and verifies`() = runTest {
        val transport = RecordingTransport()
        val repository = repo(transport)
        repository.switchRoom("room-a")

        repository.send("привет")

        val wire = transport.sent.filterIsInstance<ChatMessageWire>().single()
        assertTrue(
            "подпись сходится с каноническими полями",
            MessageSigner.verify(
                publicKeyBase64 = wire.senderKey,
                payload = MessageSigner.chatPayload(
                    roomId = "room-a",
                    senderId = "alice",
                    id = "m1",
                    sentAtMillis = 1_000L,
                    replyTo = null,
                    text = "привет",
                    imageBase64 = null,
                    imageChunks = null,
                ),
                signatureBase64 = wire.signature,
            ),
        )
    }

    @Test
    fun `outgoing chat signs with full 256-bit signing domain when configured`() = runTest {
        val domain = "ab".repeat(32)
        val transport = RecordingTransport()
        val repository = ChatRepository(
            transport = transport,
            scope = backgroundScope,
            clock = { 1_000L },
            newId = { "m1" },
            localId = "alice",
            localName = "Alice",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
            signingRoomId = { domain },
        )
        repository.switchRoom("room-a")

        repository.send("привет")

        val wire = transport.sent.filterIsInstance<ChatMessageWire>().single()
        val senderId = "alice"
        val payload = MessageSigner.chatPayload(
            roomId = domain,
            senderId = senderId,
            id = "m1",
            sentAtMillis = 1_000L,
            replyTo = null,
            text = "привет",
            imageBase64 = null,
            imageChunks = null,
        )
        assertTrue(
            "подпись должна сходиться с 64-hex доменом",
            MessageSigner.verify(wire.senderKey, payload, wire.signature),
        )
        val shortPayload = MessageSigner.chatPayload(
            roomId = "room-a",
            senderId = senderId,
            id = "m1",
            sentAtMillis = 1_000L,
            replyTo = null,
            text = "привет",
            imageBase64 = null,
            imageChunks = null,
        )
        assertTrue(
            "короткий 32-битный домен не должен принимать эту подпись",
            !MessageSigner.verify(wire.senderKey, shortPayload, wire.signature),
        )
    }

    @Test
    fun `resigner re-signs local messages for legacy domain and skips foreign ones`() = runTest {
        val domain = "cd".repeat(32)
        val legacy = domain.take(8)
        val signing = ChatMessageSigning(SoftwareDeviceIdentity, UnconfinedTestDispatcher(testScheduler)) { domain }
        val wire = ChatMessageWire(
            id = "m1",
            text = "hello",
            sentAtMillis = 1L,
            senderId = "alice",
            senderKey = SoftwareDeviceIdentity.publicKeyBase64(),
        )
        val signed = signing.sign(wire)
        assertTrue(
            MessageSigner.verify(
                signed.senderKey,
                canonicalPayload(domain, signed),
                signed.signature,
            ),
        )

        val legacySigned = signing.resign(signed, legacy) as ChatMessageWire
        assertTrue(
            "legacy-пир проверяет подпись в 32-битном домене",
            MessageSigner.verify(
                legacySigned.senderKey,
                canonicalPayload(legacy, legacySigned),
                legacySigned.signature,
            ),
        )
        assertTrue(
            "та же подпись не должна сходиться в 256-битном домене",
            !MessageSigner.verify(
                legacySigned.senderKey,
                canonicalPayload(domain, legacySigned),
                legacySigned.signature,
            ),
        )
        assertNull("дефолтный домен не требует переподписи", signing.resign(signed, domain))
        assertNull(
            "чужое сообщение не переподписывается ключом хоста",
            signing.resign(signed.copy(senderKey = "someone-else"), legacy),
        )
    }

    @Test
    fun `identity key access and signing run off the caller thread`() = runTest {
        val callerThread = Thread.currentThread()
        val identity = object : DeviceIdentity {
            override fun publicKeyBase64(): String {
                assertNotSame("Keystore public key lookup must leave the caller thread", callerThread, Thread.currentThread())
                return SoftwareDeviceIdentity.publicKeyBase64()
            }

            override fun sign(data: ByteArray): String {
                assertNotSame("Keystore signing must leave the caller thread", callerThread, Thread.currentThread())
                return SoftwareDeviceIdentity.sign(data)
            }
        }
        val signer = ChatMessageSigning(identity) { "room-a" }

        val signed = signer.sign(ChatMessageWire(id = "m1", text = "hello", sentAtMillis = 1_000L))

        assertTrue(!signed.signature.isNullOrBlank())
    }

    @Test
    fun `edit and delete carry signatures`() = runTest {
        val transport = RecordingTransport()
        val repository = repo(transport)
        repository.switchRoom("room-a")
        repository.send("было")

        repository.edit("m1", "стало")
        repository.delete("m1")

        val edit = transport.sent.filterIsInstance<ChatEdit>().single()
        assertTrue(
            MessageSigner.verify(
                edit.senderKey,
                MessageSigner.editPayload("room-a", "alice", "m1", "стало"),
                edit.signature,
            ),
        )
        val delete = transport.sent.filterIsInstance<ChatDelete>().single()
        assertTrue(
            MessageSigner.verify(
                delete.senderKey,
                MessageSigner.deletePayload("room-a", "alice", "m1"),
                delete.signature,
            ),
        )
    }

    @Test
    fun `reaction carries signature`() = runTest {
        val transport = RecordingTransport()
        val repository = repo(transport)
        repository.switchRoom("room-a")
        repository.send("привет")

        repository.react("m1", "👍")

        val reaction = transport.sent.filterIsInstance<Reaction>().single()
        assertTrue(
            MessageSigner.verify(
                reaction.senderKey,
                MessageSigner.reactionPayload("room-a", "alice", "m1", "👍"),
                reaction.signature,
            ),
        )
    }

    @Test
    fun `image chunks are signed and attributed`() = runTest {
        val transport = RecordingTransport()
        val repository = repo(transport)
        repository.switchRoom("room-a")

        repository.sendImage("AAAA")

        val chunk = transport.sent.filterIsInstance<ChatImageChunk>().single()
        assertEquals("alice", chunk.senderId)
        assertTrue(
            MessageSigner.verify(
                chunk.senderKey,
                MessageSigner.chunkPayload("room-a", "alice", "m1", 0, 1, "AAAA"),
                chunk.signature,
            ),
        )
    }
}
