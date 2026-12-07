package dev.trainchat.proto

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MessageCodecTest {

    @Test
    fun `image chunk round trip`() {
        val original = dev.trainchat.proto.ChatImageChunk(
            messageId = "m-1",
            index = 2,
            total = 6,
            data = "A".repeat(40_000),
        )

        val bytes = MessageCodec.encode(original)
        val restored = MessageCodec.decode(bytes)

        assertEquals(original, restored)
        assertTrue("чадк компактен: ${bytes.size}", bytes.size < 65_519)
    }

    @Test
    fun `hello round trip`() {
        val original = Hello(role = Role.HOST, deviceName = "Pixel 7", fileSha256 = "abc123")

        val restored = MessageCodec.decode(MessageCodec.encode(original))

        assertEquals(original, restored)
    }

    @Test
    fun `hello keeps media identity`() {
        val original = Hello(
            role = Role.GUEST,
            deviceName = "Pixel 7",
            media = MediaInfo(
                name = "movie.mp4",
                sizeBytes = 1_400_000_000,
                durationMs = 5_400_000,
            ),
        )

        assertEquals(original, MessageCodec.decode(MessageCodec.encode(original)))
    }

    @Test
    fun `welcome round trip`() {
        val original = Welcome(deviceName = "Galaxy S23", fileSha256 = null)

        assertEquals(original, MessageCodec.decode(MessageCodec.encode(original)))
    }

    @Test
    fun `ping and pong keep timing`() {
        val ping = Ping(nonce = 42L, sentAtNanos = 1_000_000L)

        assertEquals(ping, MessageCodec.decode(MessageCodec.encode(ping)))
    }

    @Test
    fun `keepalive is a singleton`() {
        assertEquals(Keepalive, MessageCodec.decode(MessageCodec.encode(Keepalive)))
    }

    @Test
    fun `hello stays compact`() {
        val bytes = MessageCodec.encode(Hello(role = Role.GUEST, deviceName = "Pixel 7 Pro"))

        assertTrue("hello is ${bytes.size} bytes", bytes.size < 64)
    }

    @Test
    fun `corrupted payload is rejected`() {
        assertThrows(SerializationException::class.java) {
            MessageCodec.decode(byteArrayOf(0x7F, 0x00, 0x13, 0x37))
        }
    }

    @Test
    fun `bye round trip`() {
        val original = Bye(reason = "done")

        assertEquals(original, MessageCodec.decode(MessageCodec.encode(original)))
    }
}
