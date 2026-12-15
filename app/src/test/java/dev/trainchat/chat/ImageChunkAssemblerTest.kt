package dev.trainchat.chat

import dev.trainchat.proto.ChatImageChunk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImageChunkAssemblerTest {

    @Test
    fun `conflicting duplicate cannot replace an occupied chunk slot`() = runTest {
        val assembler = ImageChunkAssembler(backgroundScope, UnconfinedTestDispatcher(testScheduler)) { true }
        assertTrue(assembler.begin("photo", 2, "sender", "key"))

        assertNull(assembler.add(chunk("photo", 0, 2, "AAAA")))
        assertNull(assembler.add(chunk("photo", 0, 2, "BBBB")))
        assertEquals("AAAACCCC", assembler.add(chunk("photo", 1, 2, "CCCC")))
        assertEquals(0, assembler.pendingCharacterCount)
    }

    @Test
    fun `pending photo bytes stay within the global budget`() = runTest {
        val assembler = ImageChunkAssembler(backgroundScope, UnconfinedTestDispatcher(testScheduler)) { true }
        val payload = "A".repeat(ChatRepository.IMAGE_CHUNK_BYTES)
        repeat(ChatRepository.MAX_PENDING_IMAGES) { image ->
            assertTrue(assembler.begin("photo-$image", 64, "sender-$image", "key-$image"))
        }
        assertFalse(assembler.begin("overflow", 1, "other", "other-key"))

        var index = 0
        var accepted = 0
        while (accepted < 100) {
            val image = accepted % ChatRepository.MAX_PENDING_IMAGES
            val chunkIndex = index % 64
            val data = chunk("photo-$image", chunkIndex, 64, payload, "sender-$image", "key-$image")
            val before = assembler.pendingCharacterCount
            assembler.add(data)
            val after = assembler.pendingCharacterCount
            assertTrue(after <= MAX_PENDING_IMAGE_CHARS)
            if (after > before) {
                accepted++
            } else {
                break
            }
            index++
        }

        assertEquals(MAX_PENDING_IMAGE_CHARS, assembler.pendingCharacterCount)
    }

    private fun chunk(
        messageId: String,
        index: Int,
        total: Int,
        data: String,
        senderId: String = "sender",
        senderKey: String = "key",
    ) = ChatImageChunk(
        messageId = messageId,
        index = index,
        total = total,
        data = data,
        senderId = senderId,
        senderKey = senderKey,
    )
}
