package dev.trainchat.crypto

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomIdTest {

    @Test
    fun `room id is first four bytes of sha256`() {
        // Ровно этот префикс хранится в истории комнат 2.3.2: после
        // обновления она должна продолжать открываться.
        assertEquals("66687aad", RoomId.ofPsk(ByteArray(32)))
    }

    @Test
    fun `same psk gives same room id`() {
        val psk = ByteArray(32) { it.toByte() }
        assertEquals(RoomId.ofPsk(psk), RoomId.ofPsk(psk.copyOf()))
    }

    @Test
    fun `different psk gives different room id`() {
        assertNotEquals(
            RoomId.ofPsk(ByteArray(32) { 1 }),
            RoomId.ofPsk(ByteArray(32) { 2 }),
        )
    }

    @Test
    fun `signing id is full sha256 and legacy room id is its prefix`() {
        val psk = ByteArray(32) { it.toByte() }
        val signing = RoomId.signingIdOfPsk(psk)
        assertEquals(64, signing.length)
        assertTrue(signing.all { it in '0'..'9' || it in 'a'..'f' })
        assertEquals(RoomId.ofPsk(psk), signing.take(8))
        assertEquals(signing, RoomId.signingIdOfPsk(psk.copyOf()))
    }

    @Test
    fun `signing id includes all 256 bits of the psk digest`() {
        val signing = RoomId.signingIdOfPsk(ByteArray(32))
        assertEquals(
            "66687aadf862bd776c8fc18b8e9f8e20089714856ee233b3902a591d0d5f2925",
            signing,
        )
        assertEquals("66687aad", signing.take(8))
    }

    @Test
    fun `room id is derived from payload psk`() {
        val psk = ByteArray(32) { (it * 7).toByte() }
        val payload = PairingPayload(
            port = 8988,
            pskBase64 = Base64.getEncoder().encodeToString(psk),
            displayName = "Pixel",
        )
        assertEquals(RoomId.ofPsk(psk), RoomId.of(payload))
        assertEquals(8, RoomId.of(payload).length)
    }
}
