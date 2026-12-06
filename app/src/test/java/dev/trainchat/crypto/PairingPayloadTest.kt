package dev.trainchat.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

class PairingPayloadTest {

    private val uuid = "6f1c2f8e-3a4b-4c5d-8e9f-001122334455"
    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun payload() = PairingPayload(
        hostMac = "AA:BB:CC:DD:EE:FF",
        serviceUuid = uuid,
        pskBase64 = psk,
        hostName = "Pixel 7",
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
    fun `mac is normalized to uppercase`() {
        val text = payload().encode().replace("AA:BB:CC:DD:EE:FF", "aa:bb:cc:dd:ee:ff")

        val restored = PairingPayload.decode(text)

        assertEquals("AA:BB:CC:DD:EE:FF", restored.hostMac)
    }

    @Test
    fun `broken mac is rejected`() {
        val text = payload().encode().replace("AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE")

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
        val text = payload().encode().replaceFirst("1|", "2|")

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `extra separator breaks the payload`() {
        val text = payload().encode() + "|evil"

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }
}
