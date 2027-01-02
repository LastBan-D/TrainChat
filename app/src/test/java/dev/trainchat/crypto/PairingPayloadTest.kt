package dev.trainchat.crypto

import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun `room code parsing rejects oversized input before splitting fields`() {
        val raw = payload().encode()
        val limit = PairingPayload.MAX_ENCODED_CHARS
        assertEquals(payload(), PairingPayload.decode(raw.padEnd(limit)))
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(raw.padEnd(limit + 1)) }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode("|".repeat(limit + 1)) }
    }

    @Test
    fun `v5 round trip carries host signing key`() {
        val hostKey = SoftwareDeviceIdentity.publicKeyBase64()
        val original = payload().copy(hostSigningKey = hostKey)

        val restored = PairingPayload.decode(original.encode())

        assertEquals(hostKey, restored.hostSigningKey)
        assertEquals(5, restored.version)
    }

    @Test
    fun `v5 with invalid host key is rejected`() {
        val text = payload().copy(hostSigningKey = "не-ключ").encode()

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }

    @Test
    fun `legacy v4 payload without host key is still readable`() {
        val stream = Base64.getUrlEncoder().withoutPadding().encodeToString("Pixel 7".toByteArray())
        val restored = PairingPayload.decode("4|8988|$psk|$stream|||")

        assertEquals(4, restored.version)
        assertEquals(null, restored.hostSigningKey)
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
        val text = payload().encode().replaceFirst("5|", "2|")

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

    @Test
    fun `valid host addresses are accepted`() {
        // IPv4 — четыре октета 0–255, IPv6 — литералы; пустой строке
        // отдаём true: без адреса гость ищет хост по UDP (автоопределение).
        listOf(
            "192.168.43.1", "127.0.0.1", "10.0.0.255",
            "::1", "fe80::1", "2001:DB8::1", "::192.168.1.1",
            "::1:2:192.168.1.1", "::1:2:3:192.168.1.1", "::FFFF:192.168.1.1", "",
        ).forEach {
            assertTrue("$it должен быть валидным адресом", PairingPayload.isValidHostAddress(it))
        }
    }

    @Test
    fun `invalid host addresses are rejected`() {
        listOf(
            "999.1.1.1",
            "256.0.0.1",
            "1.2.3",
            "example.com",
            "192.168.1.1;rm -rf",
            "192.168.1.1:8988",
            "1:2:3:4:5:6:7:8:9",
            "fe80::1%wlan0",
            "мусор-строка",
        ).forEach {
            assertFalse("$it не должен быть валидным адресом", PairingPayload.isValidHostAddress(it))
        }
    }

    @Test
    fun `manual host accepts mDNS names but rejects garbage`() {
        listOf("192.168.43.1", "::1", "raspberrypi.local", "host-1", " 192.168.1.1 ").forEach {
            assertTrue("$it должен быть валидным ручным адресом", PairingPayload.isValidManualHost(it))
        }
        listOf("192.168.1.1;rm -rf", "999.1.1.1", "мусор-строка", "a b").forEach {
            assertFalse("$it не должен быть валидным ручным адресом", PairingPayload.isValidManualHost(it))
        }
    }

    @Test
    fun `payload with invalid host address is rejected`() {
        // Адрес из QR уходит в InetSocketAddress: мусор в декодере,
        // а не в цикле ретраев.
        val text = payload().copy(hostAddress = "example.com").encode()

        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(text) }
    }
}
