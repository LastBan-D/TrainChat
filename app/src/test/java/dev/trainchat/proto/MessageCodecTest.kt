package dev.trainchat.proto

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalSerializationApi::class)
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
        val original = Hello(role = Role.HOST, deviceName = "Pixel 7")

        val restored = MessageCodec.decode(MessageCodec.encode(original))

        assertEquals(original, restored)
    }

    @Test
    fun `hello round trip keeps legacy and v2 key proofs`() {
        val original = Hello(
            role = Role.GUEST,
            deviceName = "Pixel 7",
            signingKey = "key",
            keyProof = "legacy-proof",
            keyProofV2 = "v2-proof",
        )

        val restored = MessageCodec.decode(MessageCodec.encode(original)) as Hello

        assertEquals(original, restored)
        assertEquals("legacy-proof", restored.keyProof)
        assertEquals("v2-proof", restored.keyProofV2)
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
        val original = Welcome(deviceName = "Galaxy S23")

        assertEquals(original, MessageCodec.decode(MessageCodec.encode(original)))
    }

    @Test
    fun `ping and pong keep timing`() {
        val ping = Ping(nonce = 42L, sentAtNanos = 1_000_000L)

        assertEquals(ping, MessageCodec.decode(MessageCodec.encode(ping)))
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
        val original = Bye(reason = CloseReason.Unknown("done"))

        assertEquals(original, MessageCodec.decode(MessageCodec.encode(original)))
    }

    @Test
    fun `typed wire values preserve legacy strings and unknown values`() {
        assertEquals(
            SystemEvent(kind = SystemEventKind.Join),
            MessageCodec.decode(MessageCodec.encode(SystemEvent(kind = SystemEventKind.Join))),
        )
        assertEquals(
            SystemEvent(kind = SystemEventKind.Unknown("future_event")),
            MessageCodec.decode(
                MessageCodec.encode(SystemEvent(kind = SystemEventKind.Unknown("future_event"))),
            ),
        )
        assertEquals(
            Bye(CloseReason.RoomClosed),
            MessageCodec.decode(MessageCodec.encode(Bye(CloseReason.RoomClosed))),
        )
        assertEquals(
            Bye(CloseReason.Unknown("future_reason")),
            MessageCodec.decode(MessageCodec.encode(Bye(CloseReason.Unknown("future_reason")))),
        )
    }

    /**
     * 2.3.3 отправлял `fileSha256` прямо в `Hello`/`Welcome`/`MediaUpdate`.
     * Поле удалено, но старый пир не должен из-за этого рвать сессию.
     */
    @Test
    fun `hello from older version with removed field still decodes`() {
        val body = LegacyHello(role = Role.GUEST, deviceName = "Old Pixel", fileSha256 = "abc123")

        val decoded = MessageCodec.decode(
            polymorphic("hello", Cbor.encodeToByteArray(LegacyHello.serializer(), body)),
        )

        assertEquals(Hello(role = Role.GUEST, deviceName = "Old Pixel"), decoded)
    }

    @Test
    fun `media update anchor request round trips and defaults to false for legacy frames`() {
        val request = MediaUpdate(
            media = MediaInfo(name = "movie.mp4", sizeBytes = 1_000L),
            requestAnchor = true,
        )
        assertEquals(request, MessageCodec.decode(MessageCodec.encode(request)))

        val legacy = MediaUpdate(media = MediaInfo(name = "movie.mp4", sizeBytes = 1_000L))
        assertEquals(
            MediaUpdate(media = MediaInfo(name = "movie.mp4", sizeBytes = 1_000L), requestAnchor = false),
            MessageCodec.decode(MessageCodec.encode(legacy)),
        )
    }

    @Test
    fun `media update from older version with removed field still decodes`() {
        val body = LegacyMediaUpdate(
            fileSha256 = "abc123",
            media = MediaInfo(name = "movie.mp4", sizeBytes = 1_000L),
        )

        val decoded = MessageCodec.decode(
            polymorphic("media_update", Cbor.encodeToByteArray(LegacyMediaUpdate.serializer(), body)),
        )

        assertEquals(
            MediaUpdate(media = MediaInfo(name = "movie.mp4", sizeBytes = 1_000L)),
            decoded,
        )
    }

    /** Полиморфный CBOR — массив из двух элементов: [имя подтипа, тело]. */
    private fun polymorphic(type: String, body: ByteArray): ByteArray {
        val name = type.toByteArray()
        val header = when {
            name.size < 24 -> byteArrayOf((0x60 + name.size).toByte())
            name.size < 256 -> byteArrayOf(0x78.toByte(), name.size.toByte())
            else -> byteArrayOf(
                0x79.toByte(),
                (name.size shr 8).toByte(),
                name.size.toByte(),
            )
        }
        return byteArrayOf(0x82.toByte()) + header + name + body
    }

    @Serializable
    private data class LegacyHello(
        val role: Role,
        val deviceName: String,
        val fileSha256: String? = null,
    )

    @Serializable
    private data class LegacyMediaUpdate(
        val fileSha256: String? = null,
        val media: MediaInfo? = null,
    )

    private companion object {
        val Cbor = kotlinx.serialization.cbor.Cbor {
            ignoreUnknownKeys = true
        }
    }
}
