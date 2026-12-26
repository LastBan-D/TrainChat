package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Role
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers remaining [ImageChunkAssembler], [SignedMessageVerifier] and store default contract branches. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatMiscBranchCoverageTest {

    private fun msg(
        id: String,
        isMine: Boolean = false,
        isSystem: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        senderId: String? = if (isMine) "me" else "peer",
        imagePending: Boolean = false,
    ) = ChatMessage(
        id = id,
        text = "text $id",
        sentAtMillis = 1_000L,
        isMine = isMine,
        status = status,
        senderId = senderId,
        isSystem = isSystem,
        imagePending = imagePending,
    )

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

    @Test
    fun `assembler rejects oversized aggregate image and accepts duplicate identical chunk`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val assembler = ImageChunkAssembler(scope, dispatcher) { true }
            assertTrue(assembler.begin("dupe", 2, "sender", "key"))
            assertNull(
                assembler.add(
                    ChatImageChunk("dupe", 0, 2, "AAAA", "sender", "key"),
                ),
            )
            assertNull(
                assembler.add(
                    ChatImageChunk("dupe", 0, 2, "AAAA", "sender", "key"),
                ),
            )
            assertEquals(
                "AAAACCCC",
                assembler.add(ChatImageChunk("dupe", 1, 2, "CCCC", "sender", "key")),
            )
            assertFalse(assembler.contains("dupe"))
            assertEquals(0, assembler.pendingCharacterCount)

            val payload = "A".repeat(ChatRepository.IMAGE_CHUNK_BYTES)
            assertTrue(assembler.begin("big", 7, "sender", "key"))
            for (index in 0 until 6) {
                assertNull(
                    assembler.add(
                        ChatImageChunk("big", index, 7, payload, "sender", "key"),
                    ),
                )
            }
            assertNull(
                assembler.add(
                    ChatImageChunk("big", 6, 7, payload, "sender", "key"),
                ),
            )
            assertFalse(assembler.contains("big"))
            assertEquals(0, assembler.pendingCharacterCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `verifyFromHost covers blank null keys invalid fallback and host key pinning`() {
        val verifier = SignedMessageVerifier()
        val domain = "ab".repeat(32)
        val legacyDomain = domain.take(8)
        val key = SoftwareDeviceIdentity.publicKeyBase64()
        val host = DeviceInfo(role = Role.HOST, name = "Host", id = "host", signingKey = key)
        val wire = ChatMessageWire(
            id = "m1",
            text = "hi",
            sentAtMillis = 1_000L,
            senderId = "guest",
            senderKey = key,
        )
        val signed = wire.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(domain, wire)))
        val legacySigned = wire.copy(
            signature = SoftwareDeviceIdentity.sign(canonicalPayload(legacyDomain, wire)),
        )

        assertNull(verifier.verifyFromHost(signed.copy(signature = null), domain, host))
        assertNull(verifier.verifyFromHost(signed.copy(signature = " "), domain, host))
        assertNull(verifier.verifyFromHost(signed.copy(senderId = null), domain, host))
        assertNull(verifier.verifyFromHost(signed.copy(senderKey = null), domain, host))
        assertNull(
            verifier.verifyFromHost(legacySigned, domain, host, fallbackRoomId = "ff".repeat(32)),
        )
        assertSame(legacySigned, verifier.verifyFromHost(legacySigned, domain, host, fallbackRoomId = legacyDomain))
        assertSame(
            legacySigned,
            verifier.verifyFromHost(legacySigned, domain, host = null, fallbackRoomId = legacyDomain),
        )

        val other = EphemeralIdentity()
        val spoofWire = ChatMessageWire(
            id = "m2",
            text = "hi",
            sentAtMillis = 1_000L,
            senderId = "host",
            senderKey = other.publicKeyBase64(),
        )
        val spoofSigned = spoofWire.copy(signature = other.sign(canonicalPayload(domain, spoofWire)))
        assertNull(verifier.verifyFromHost(spoofSigned, domain, host))

        val hostWire = ChatMessageWire(
            id = "m3",
            text = "hi",
            sentAtMillis = 1_000L,
            senderId = "host",
            senderKey = key,
        )
        val hostSigned = hostWire.copy(signature = SoftwareDeviceIdentity.sign(canonicalPayload(domain, hostWire)))
        assertSame(hostSigned, verifier.verifyFromHost(hostSigned, domain, host))
    }

    private class MinimalStore : MessageStore {
        var savedPending: Pair<String, List<ChatMessage>>? = null

        override fun savePending(roomId: String, messages: List<ChatMessage>): Boolean {
            savedPending = roomId to messages
            return super.savePending(roomId, messages)
        }

        override fun load(roomId: String): List<ChatMessage> = emptyList()
        override fun save(roomId: String, messages: List<ChatMessage>): Boolean = true
        override fun clear(): Boolean = true
    }

    private class MinimalPagedStore : PagedMessageStore {
        var records: List<ChatMessage> = emptyList()
        var openResult: HistoryLoad? = null
        var upserted: List<ChatMessage>? = null
        var lastLimit: Int = -1

        override fun load(roomId: String): List<ChatMessage> = records
        override fun save(roomId: String, messages: List<ChatMessage>): Boolean = true
        override fun clear(): Boolean = true

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            lastLimit = limit
            return openResult ?: HistoryLoad.Loaded(records)
        }

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad = HistoryLoad.Empty
        override fun findById(roomId: String, id: String): ChatMessage? = records.firstOrNull { it.id == id }

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            upserted = messages
            val byId = records.associateBy { it.id }.toMutableMap()
            messages.forEach { byId[it.id] = it }
            records = byId.values.toList()
            return true
        }

        override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
            records = records.filterNot { it.id in ids }
            return true
        }

        override fun markAllRead(roomId: String): Boolean = true
        override fun findRetryableMine(
            roomId: String,
            sinceMillis: Long,
            recipientKey: String?,
        ): List<ChatMessage> = records.filter { it.isMine }
    }

    @Test
    fun `minimal MessageStore defaults bridge pending changes`() {
        val store = MinimalStore()
        assertEquals(PendingChanges(), store.loadPendingChanges("room-a"))
        assertTrue(store.loadPending("room-a").orEmpty().isEmpty())
        val changes = PendingChanges(messages = listOf(msg("p1")), readIds = setOf("p2"), deletedIds = setOf("p3"))
        assertFalse(store.savePendingChanges("room-a", changes))
        assertEquals("room-a" to changes.messages, store.savedPending)
        assertTrue(store.clearPending("room-a"))
    }

    @Test
    fun `minimal PagedMessageStore defaults mark read scan receipts and unread`() {
        val store = MinimalPagedStore()
        assertTrue(store.supportsPaging)
        assertTrue(store.markRead("room-a", emptySet()))
        assertNull(store.upserted)
        assertNull(store.unreadCount("room-a"))

        store.records = listOf(msg("read"))
        assertTrue(store.markRead("room-a", setOf("read")))
        assertEquals(MessageStatus.Read, store.findById("room-a", "read")?.status)
        assertEquals(listOf("read"), store.upserted?.map { it.id })

        store.records = listOf(
            msg("mine", isMine = true),
            msg("system", isSystem = true),
            msg("done", status = MessageStatus.Read),
            msg("incomplete", imagePending = true),
        )
        store.upserted = null
        assertTrue(store.markRead("room-a", setOf("mine", "system", "done", "incomplete", "missing")))
        assertNull(store.upserted)
        assertTrue(store.records.any { it.hasIncompleteImage })

        store.records = listOf(
            msg("valid", status = MessageStatus.Read, senderId = "peer"),
            msg("blank", status = MessageStatus.Read, senderId = " "),
            msg("null-sender", status = MessageStatus.Read, senderId = null),
            msg("mine", isMine = true, status = MessageStatus.Read, senderId = "peer"),
            msg("system", isSystem = true, status = MessageStatus.Read, senderId = "peer"),
            msg("incomplete", status = MessageStatus.Read, imagePending = true, senderId = "peer"),
            msg("delivered", status = MessageStatus.Delivered, senderId = "peer"),
        )
        assertEquals(listOf("valid" to "peer"), store.findReadReceiptTargets("room-a"))
        assertEquals(PagedMessageStore.READ_RECEIPT_SCAN_PAGE, store.lastLimit)

        store.openResult = HistoryLoad.Error
        assertTrue(store.findReadReceiptTargets("room-a").isEmpty())
        assertEquals(PagedMessageStore.READ_RECEIPT_SCAN_PAGE, store.lastLimit)
    }
}
