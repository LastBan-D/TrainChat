package dev.trainchat.chat

import dev.trainchat.proto.ChatImageChunk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Covers assembly guards, timeouts, budgets and validation in [ImageChunkAssembler]. */
@OptIn(ExperimentalCoroutinesApi::class)
class ImageChunkAssemblerCoverageTest {

    private fun chunk(
        messageId: String = "photo",
        index: Int = 0,
        total: Int = 1,
        data: String = "AAAA",
        senderId: String? = "sender",
        senderKey: String? = "key",
    ) = ChatImageChunk(
        messageId = messageId,
        index = index,
        total = total,
        data = data,
        senderId = senderId,
        senderKey = senderKey,
    )

    @Test
    fun `begin rejects conflicting headers and accepts matching duplicate`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val assembler = ImageChunkAssembler(scope, dispatcher) { true }
            assertTrue(assembler.begin("photo", 2, "sender", "key"))
            assertTrue(assembler.begin("photo", 2, "sender", "key"))
            assertFalse(assembler.begin("photo", 3, "sender", "key"))
            assertFalse(assembler.begin("photo", 2, "other", "key"))
            assertFalse(assembler.begin("photo", 2, "sender", "other-key"))
            assertEquals(1, assembler.size)
            assertTrue(assembler.contains("photo"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `verified retry can replace layout but not author or reuse old slots`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val assembler = ImageChunkAssembler(backgroundScope, dispatcher) { true }
        assertTrue(assembler.begin("photo", 2, "sender", "key"))
        assertNull(assembler.add(chunk(index = 0, total = 2, data = "OLD")))
        assertFalse(assembler.begin("photo", 3, "other", "key", allowRechunk = true))
        assertFalse(assembler.begin("photo", 3, "sender", "other-key", allowRechunk = true))
        assertEquals(3, assembler.pendingCharacterCount)
        assertTrue(assembler.begin("photo", 3, "sender", "key", allowRechunk = true))
        assertEquals(0, assembler.pendingCharacterCount)
        assertNull(assembler.add(chunk(index = 1, total = 2, data = "STALE")))
        assertNull(assembler.add(chunk(index = 0, total = 3, data = "AA")))
        assertNull(assembler.add(chunk(index = 1, total = 3, data = "BB")))
        assertEquals("AABBCC", assembler.add(chunk(index = 2, total = 3, data = "CC")))
        assertEquals(0, assembler.pendingCharacterCount)
    }

    @Test
    fun `pending assembly expires after transfer timeout and releases stored characters`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val assembler = ImageChunkAssembler(scope, dispatcher) { true }
            assertTrue(assembler.begin("photo", 2, "sender", "key"))
            assertNull(assembler.add(chunk(index = 0, total = 2, data = "AAAA")))
            assertEquals(4, assembler.pendingCharacterCount)

            advanceTimeBy(120_000L)
            runCurrent()

            assertEquals(0, assembler.size)
            assertEquals(0, assembler.pendingCharacterCount)
            assertNull(assembler.add(chunk(index = 1, total = 2, data = "BBBB")))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `add rejects unknown message sender mismatch blank identity and malformed chunk metadata`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val assembler = ImageChunkAssembler(scope, dispatcher) { true }
            assertNull(assembler.add(chunk(messageId = "missing")))

            assertTrue(assembler.begin("photo", 2, "sender", "key"))
            assertNull(assembler.add(chunk(senderId = "other")))
            assertNull(assembler.add(chunk(senderKey = "other-key")))
            assertNull(assembler.add(chunk(total = 3)))
            assertNull(assembler.add(chunk(index = 2)))
            assertNull(assembler.add(chunk(data = "A".repeat(ChatRepository.IMAGE_CHUNK_BYTES + 17))))
            assertEquals(0, assembler.pendingCharacterCount)

            assertTrue(assembler.begin("blank", 1, null, null))
            assertNull(assembler.add(chunk(messageId = "blank", senderId = null, senderKey = null)))

            assertTrue(assembler.begin("blank-key", 1, "sender", " "))
            assertNull(assembler.add(chunk(messageId = "blank-key", senderKey = " ")))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `add rejects partial blank identities out of bounds indexes and accepts exact chunk size`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val assembler = ImageChunkAssembler(scope, dispatcher) { false }
            assertTrue(assembler.begin("blank-id", 1, null, "key"))
            assertNull(assembler.add(chunk(messageId = "blank-id", senderId = null, senderKey = "key")))
            assertTrue(assembler.begin("blank-key-only", 1, "sender", null))
            assertNull(assembler.add(chunk(messageId = "blank-key-only", senderId = "sender", senderKey = null)))
            assertTrue(assembler.begin("blank-id-only", 1, " ", "key"))
            assertNull(assembler.add(chunk(messageId = "blank-id-only", senderId = " ", senderKey = "key")))

            assertTrue(assembler.begin("photo", 2, "sender", "key"))
            assertNull(assembler.add(chunk(messageId = "photo", index = -1, total = 2)))
            assertNull(assembler.add(chunk(messageId = "photo", index = 2, total = 2)))
            val maxChunk = "A".repeat(ChatRepository.IMAGE_CHUNK_BYTES + 16)
            assertNull(assembler.add(chunk(messageId = "photo", index = 0, total = 2, data = maxChunk)))
            assertEquals(maxChunk.length, assembler.pendingCharacterCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `assembly rejects validator failure and pending removal during validation`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            var validator: (String) -> Boolean = { false }
            lateinit var assembler: ImageChunkAssembler
            assembler = ImageChunkAssembler(scope, dispatcher) { validator(it) }

            assertTrue(assembler.begin("photo", 1, "sender", "key"))
            assertNull(assembler.add(chunk()))
            assertFalse(assembler.contains("photo"))

            assertTrue(assembler.begin("photo", 1, "sender", "key"))
            validator = {
                assembler.remove("photo")
                true
            }
            assertNull("removal during validation cancels assembly publication", assembler.add(chunk()))
            assertEquals(0, assembler.pendingCharacterCount)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `remove and clear cancel pending images and reset character budget`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val assembler = ImageChunkAssembler(scope, dispatcher) { true }
            assertTrue(assembler.begin("first", 2, "sender", "key"))
            assertTrue(assembler.begin("second", 2, "sender", "key"))
            assembler.add(chunk(messageId = "first", index = 0, total = 2, data = "AAAA"))
            assertEquals(4, assembler.pendingCharacterCount)

            assembler.remove("first")
            assertEquals(1, assembler.size)
            assertEquals(0, assembler.pendingCharacterCount)
            assembler.remove("unknown")

            assembler.add(chunk(messageId = "second", index = 0, total = 2, data = "BBBB"))
            assertEquals(4, assembler.pendingCharacterCount)
            assembler.clear()
            assertEquals(0, assembler.size)
            assertEquals(0, assembler.pendingCharacterCount)
            assertFalse(assembler.contains("second"))

            advanceTimeBy(120_000L)
            runCurrent()
            assertEquals(0, assembler.size)
        } finally {
            scope.cancel()
        }
    }
}
