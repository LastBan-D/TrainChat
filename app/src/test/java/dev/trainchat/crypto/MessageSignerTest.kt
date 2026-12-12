package dev.trainchat.crypto

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Канонические байты и проверка подписи. */
class MessageSignerTest {

    private val identity = SoftwareDeviceIdentity

    @Test
    fun `signature verifies only for its own payload`() {
        val payload = MessageSigner.chatPayload(
            roomId = "room-a",
            senderId = "alice",
            id = "m1",
            sentAtMillis = 100L,
            replyTo = null,
            text = "привет",
            imageBase64 = null,
            imageChunks = null,
        )
        val signature = identity.sign(payload)

        assertTrue(MessageSigner.verify(identity.publicKeyBase64(), payload, signature))
    }

    @Test
    fun `edited text does not verify under the original signature`() {
        val payload = MessageSigner.chatPayload(
            roomId = "room-a",
            senderId = "alice",
            id = "m1",
            sentAtMillis = 100L,
            replyTo = null,
            text = "привет",
            imageBase64 = null,
            imageChunks = null,
        )
        val forged = MessageSigner.chatPayload(
            roomId = "room-a",
            senderId = "alice",
            id = "m1",
            sentAtMillis = 100L,
            replyTo = null,
            text = "подмена",
            imageBase64 = null,
            imageChunks = null,
        )

        assertFalse(
            MessageSigner.verify(
                identity.publicKeyBase64(),
                forged,
                identity.sign(payload),
            ),
        )
    }

    @Test
    fun `another key cannot sign for the victim`() {
        val payload = MessageSigner.deletePayload("room-a", "alice", "m1")
        val other = TestIdentity()

        assertFalse(
            MessageSigner.verify(
                identity.publicKeyBase64(),
                payload,
                other.sign(payload),
            ),
        )
        assertTrue(MessageSigner.verify(other.publicKeyBase64(), payload, other.sign(payload)))
    }

    @Test
    fun `field boundaries are unambiguous`() {
        val a = MessageSigner.editPayload("room", "alice", "id", "a|b")
        val b = MessageSigner.editPayload("room", "alice", "id|a", "b")

        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `missing signature or key is rejected`() {
        val payload = MessageSigner.reactionPayload("room", "alice", "m1", "👍")

        assertFalse(MessageSigner.verify(null, payload, identity.sign(payload)))
        assertFalse(MessageSigner.verify(identity.publicKeyBase64(), payload, null))
        assertFalse(MessageSigner.verify("не ключ", payload, "не подпись"))
    }

    private class TestIdentity : DeviceIdentity {
        private val keyPair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

        override fun publicKeyBase64(): String = Base64.getEncoder().encodeToString(keyPair.public.encoded)

        override fun sign(data: ByteArray): String {
            val signature = Signature.getInstance("SHA256withECDSA")
            signature.initSign(keyPair.private)
            signature.update(data)
            return Base64.getEncoder().encodeToString(signature.sign())
        }
    }
}
