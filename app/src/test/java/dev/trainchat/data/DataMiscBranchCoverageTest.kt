package dev.trainchat.data

import dev.trainchat.crypto.DeviceIdentityVerifier
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.autoMatchMovie
import dev.trainchat.model.ChatMessage
import java.io.ByteArrayInputStream
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DataMiscBranchCoverageTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun movie(
        uri: String,
        sha256: String? = null,
        sizeBytes: Long? = 100L,
        durationMs: Long? = 5_000L,
    ) = LibraryMovie(
        uri = uri,
        name = "movie.mp4",
        durationMs = durationMs,
        sizeBytes = sizeBytes,
        sha256 = sha256,
    )

    @Test
    fun `autoMatchMovie treats blank sha as unknown and requires both size and duration`() {
        val target = movie("content://videos/target", sha256 = "   ")
        val remoteWithBlankSha = dev.trainchat.proto.MediaInfo(
            name = "other.mp4",
            sizeBytes = 100L,
            durationMs = 5_000L,
            sha256 = "   ",
        )
        assertEquals(target, autoMatchMovie(listOf(target), remoteWithBlankSha, localSelection = null))

        val remoteKnownSha = dev.trainchat.proto.MediaInfo(
            sizeBytes = 100L,
            durationMs = 5_000L,
            sha256 = "remote-sha",
        )
        assertEquals(
            "local blank sha remains metadata-compatible",
            target,
            autoMatchMovie(listOf(target), remoteKnownSha, localSelection = null),
        )
        assertNull(
            autoMatchMovie(
                listOf(target),
                remoteKnownSha,
                localSelection = "content://videos/selected",
            ),
        )

        val knownLocal = movie("content://videos/known", sha256 = "local-sha")
        assertNull(
            "two known and different sha values never fall back to metadata",
            autoMatchMovie(listOf(knownLocal), remoteKnownSha, localSelection = null),
        )

        val wrongSize = movie("content://videos/wrong-size", sizeBytes = 101L)
        val wrongDuration = movie("content://videos/wrong-duration", durationMs = 5_001L)
        val noSize = movie("content://videos/no-size", sizeBytes = null)
        val matching = movie("content://videos/matching")
        assertEquals(
            matching,
            autoMatchMovie(
                listOf(wrongSize, wrongDuration, noSize, matching),
                dev.trainchat.proto.MediaInfo(sizeBytes = 100L, durationMs = 5_000L),
                localSelection = null,
            ),
        )
    }

    @Test
    fun `autoMatchMovie returns null when remote lacks duration or size`() {
        val target = movie("content://videos/target")
        assertNull(
            autoMatchMovie(
                listOf(target),
                dev.trainchat.proto.MediaInfo(sizeBytes = 100L, durationMs = null),
                localSelection = null,
            ),
        )
        assertNull(
            autoMatchMovie(
                listOf(target),
                dev.trainchat.proto.MediaInfo(sizeBytes = null, durationMs = 5_000L),
                localSelection = null,
            ),
        )
    }

    private fun readHeader(text: String): LegacyDocument {
        val input = ByteArrayInputStream(text.toByteArray(Charsets.UTF_8))
        return LegacyHistoryReader(json, input).readHeaderOnly()
    }

    private fun readDocument(text: String): Pair<LegacyDocument, List<ChatMessage>> {
        val collected = mutableListOf<ChatMessage>()
        val document = LegacyHistoryReader(json, ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
            .readDocument { collected += it }
        return document to collected
    }

    @Test
    fun `legacy parser accepts lowercase and uppercase hex letters in unicode escapes`() {
        val lower = """\u00aF"""
        val upper = """\u00AF"""
        val decodedHeader = readHeader("""{"roomId":"room-$lower","x":"$lower$upper"}""")
        assertEquals("room-\u00aF", decodedHeader.roomId)

        val (document, messages) = readDocument(
            """{"roomId":"room-a","messages":[{"id":"a","text":"t-$lower-$upper","sentAtMillis":1,"isMine":false,"status":"Delivered"}]}""",
        )
        assertEquals(1, document.messageCount)
        assertEquals("t-\u00aF-\u00AF", messages.single().text)

        val skipped = readHeader("""{"u":"$lower$upper","roomId":"room-b"}""")
        assertEquals("room-b", skipped.roomId)
    }

    @Test
    fun `device identity verifier validates only EC p256 public keys`() {
        val valid = SoftwareDeviceIdentity.publicKeyBase64()
        assertTrue(DeviceIdentityVerifier.isValidPublicKey(valid))
        assertFalse(DeviceIdentityVerifier.isValidPublicKey(""))
        assertFalse(DeviceIdentityVerifier.isValidPublicKey("   "))
        assertFalse(DeviceIdentityVerifier.isValidPublicKey("A".repeat(513)))
        assertFalse(DeviceIdentityVerifier.isValidPublicKey("not-base64!!!"))
        assertFalse(DeviceIdentityVerifier.isValidPublicKey("AAAA"))

        val rsaPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val rsaKey = Base64.getEncoder().encodeToString(rsaPair.public.encoded)
        assertFalse("RSA keys are outside the identity contract", DeviceIdentityVerifier.isValidPublicKey(rsaKey))

        val p384Pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val p384Key = Base64.getEncoder().encodeToString(p384Pair.public.encoded)
        assertFalse("foreign EC curves are rejected", DeviceIdentityVerifier.isValidPublicKey(p384Key))
    }

    @Test
    fun `verify rejects malformed signatures keys and data`() {
        val data = "identity payload".toByteArray()
        val validKey = SoftwareDeviceIdentity.publicKeyBase64()
        val validSignature = SoftwareDeviceIdentity.sign(data)
        assertTrue(DeviceIdentityVerifier.verify(validKey, data, validSignature))

        assertFalse(DeviceIdentityVerifier.verify("", data, validSignature))
        assertFalse(DeviceIdentityVerifier.verify("not-base64", data, validSignature))
        assertFalse(DeviceIdentityVerifier.verify(validKey, data, "not-base64"))
        assertFalse(DeviceIdentityVerifier.verify(validKey, data, Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))))
        assertFalse(DeviceIdentityVerifier.verify(validKey, "different".toByteArray(), validSignature))

        val p384Pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(p384Pair.private)
            update(data)
        }
        val encoded = Base64.getEncoder()
        assertFalse(
            DeviceIdentityVerifier.verify(
                encoded.encodeToString(p384Pair.public.encoded),
                data,
                encoded.encodeToString(signer.sign()),
            ),
        )
    }
}
