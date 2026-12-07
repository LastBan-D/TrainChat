package dev.trainchat.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PairingPayloadTest {

    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun payload() = PairingPayload(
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
        val text = payload().encode().replaceFirst("4|", "2|")

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `wifi payload round trip`() {
        val original = payload().copy(
            wifiSsid = "TrainChat-1234",
            wifiPassword = "passphrase-123",
            hostAddress = "192.168.43.1",
        )

        val restored = PairingPayload.decode(original.encode())

        assertEquals(original, restored)
        assertEquals("TrainChat-1234", restored.wifiSsid)
        assertEquals("passphrase-123", restored.wifiPassword)
        assertEquals("192.168.43.1", restored.hostAddress)
        assertTrue(restored.hasWifi)
    }

    @Test
    fun `legacy v3 payload is still readable`() {
        // Имя в v3 не base64: пробел остаётся пробелом.
        val restored = PairingPayload.decode("3|8988|$psk|Pixel 7")

        assertEquals(3, restored.version)
        assertEquals("Pixel 7", restored.displayName)
    }

    @Test
    fun `wifi ssid without password is rejected`() {
        // encode пишет пустой пароль; декодер обязан отвергнуть такую пару.
        val text = payload().copy(wifiSsid = "TrainChat").encode()

        assertThrows(IllegalArgumentException::class.java) {
            PairingPayload.decode(text)
        }
    }

    @Test
    fun `name with separator survives v4`() {
        val original = payload().copy(displayName = "Pixel|7")

        val restored = PairingPayload.decode(original.encode())

        assertEquals("Pixel|7", restored.displayName)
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
