package dev.trainchat.crypto

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandshakeTest {

    private val psk = ByteArray(32) { it.toByte() }
    private val publicKey = ByteArray(65) { (it * 3).toByte() }

    @Test
    fun `short frame is rejected`() {
        val error = runCatching { Handshake.parse(ByteArray(10)) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `unknown version is rejected`() {
        val frame = Handshake.init(publicKey, psk).copyOf()
        frame[0] = 99
        val error = runCatching { Handshake.parse(frame) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `unknown kind is rejected`() {
        val frame = Handshake.init(publicKey, psk).copyOf()
        frame[1] = 42
        val error = runCatching { Handshake.parse(frame) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `absurd key length is rejected`() {
        val frame = ByteBuffer.allocate(4 + 16)
            .put(Handshake.VERSION)
            .put(Handshake.Kind.INIT.code)
            .putShort(0x7FFF.toShort())
            .put(ByteArray(16))
            .array()
        val error = runCatching { Handshake.parse(frame) }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun `init tag binds psk and public key`() {
        val frame = Handshake.parse(Handshake.init(publicKey, psk))
        assertEquals(Handshake.Kind.INIT, frame.kind)
        assertTrue(Handshake.verify(psk, Handshake.INIT_LABEL, publicKey, frame.tag))
        assertFalse(
            "чужой PSK не должен проходить проверку",
            Handshake.verify(ByteArray(32) { 9 }, Handshake.INIT_LABEL, publicKey, frame.tag),
        )
        assertFalse(
            "подмена ключа должна ломать тег",
            Handshake.verify(psk, Handshake.INIT_LABEL, publicKey + 1, frame.tag),
        )
    }

    @Test
    fun `response binds both public keys and fail frame parses`() {
        val peer = ByteArray(65) { (it * 5).toByte() }
        val frame = Handshake.parse(Handshake.response(publicKey, psk, peer))
        assertEquals(Handshake.Kind.RESPONSE, frame.kind)
        assertTrue(Handshake.verify(psk, Handshake.RESPONSE_LABEL, peer + publicKey, frame.tag))
        assertFalse(Handshake.verify(psk, Handshake.RESPONSE_LABEL, publicKey + peer, frame.tag))

        assertEquals(Handshake.Kind.FAIL, Handshake.parse(Handshake.fail()).kind)
    }
}
