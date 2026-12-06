package dev.trainchat.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class PairingPayloadTest {

    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun payload() = PairingPayload(
        ssid = "DIRECT-TrainChat",
        passphrase = "12345678",
        port = 8988,
        pskBase64 = psk,
        displayName = "Pixel 7",
    )

    @Test
    fun `round trip`() {
        val original = payload()

        val restored = PairingPayload.decode(original.encode())

        assertEquals(original, restored)
        assertArrayEquals(original.psk(), restored.psk())
        assertEquals(32, restored.psk().size)
    }

    @Test
    fun `short passphrase is rejected`() {
        val text = payload().encode().replace("12345678", "123")

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `invalid port is rejected`() {
        val text = payload().encode().replace("|8988|", "|80|")

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `short psk is rejected`() {
        val shortPsk = Base64.getEncoder().encodeToString(ByteArray(16))
        val text = payload().encode().replace(psk, shortPsk)

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `unknown version is rejected`() {
        val text = payload().encode().replaceFirst("2|", "1|")

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `extra separator breaks the payload`() {
        val text = payload().encode() + "|evil"

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `trims whitespace around payload`() {
        val original = payload()

        val restored = PairingPayload.decode("  ${original.encode()}\n")

        assertEquals(original, restored)
    }
}
