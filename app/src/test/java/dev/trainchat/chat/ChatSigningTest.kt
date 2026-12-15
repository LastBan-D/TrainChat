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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Исходящие сообщения несут подпись установки, проверяемую по полям. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatSigningTest {

    private class RecordingTransport : ChatTransport {
        val sent = mutableListOf<Message>()
        override val incoming = MutableSharedFlow<Message>()
        override suspend fun send(message: Message) {
            sent += message
        }
    }

    private fun TestScope.repo(transport: ChatTransport) = ChatRepository(
        transport = transport,
        scope = backgroundScope,
        clock = { 1_000L },
        newId = { "m1" },
        localId = "alice",
        localName = "Alice",
        imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        imageValidator = { true },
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
