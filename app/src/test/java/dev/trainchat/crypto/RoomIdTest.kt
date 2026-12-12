package dev.trainchat.crypto

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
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
