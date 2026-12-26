package dev.trainchat.crypto

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingPayloadBranchesTest {

    private val psk: String = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })

    private fun enc(value: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.toByteArray(Charsets.UTF_8))

    private fun v3(
        port: String = "8988",
        psk: String = this.psk,
        name: String = "Pixel 7",
    ) = "3|$port|$psk|$name"

    private fun v4(
        port: String = "8988",
        psk: String = this.psk,
        name: String = enc("Pixel 7"),
        ssid: String = "",
        password: String = "",
        address: String = "",
        version: Int = 4,
    ) = "$version|$port|$psk|$name|$ssid|$password|$address"

    @Test
    fun `decode rejects empty and non numeric version`() {
        for (text in listOf("", "  ", "|8988", "abc|8988|$psk|Pixel 7")) {
            assertThrows("expected version rejection for '$text'", IllegalArgumentException::class.java) {
                PairingPayload.decode(text)
            }
        }
    }

    @Test
    fun `decode rejects unsupported version`() {
        for (version in listOf(0, 1, 2, 6, 99)) {
            assertThrows(IllegalArgumentException::class.java) {
                PairingPayload.decode(v4(version = version))
            }
        }
    }

    @Test
    fun `legacy v3 rejects wrong field count and invalid fields`() {
        val bad = listOf(
            "3|8988|$psk",
            "3|8988|$psk|Pixel 7|extra",
            v3(port = "not-a-port"),
            v3(port = "80"),
            v3(port = "65536"),
            v3(psk = "%%%"),
            v3(psk = Base64.getEncoder().encodeToString(ByteArray(16))),
            v3(name = "   "),
            v3(name = "x".repeat(33)),
        )
        for (text in bad) {
            assertThrows("expected legacy v3 rejection for '$text'", IllegalArgumentException::class.java) {
                PairingPayload.decode(text)
            }
        }
    }

    @Test
    fun `legacy v3 accepts exact boundary port and name length`() {
        val decoded = PairingPayload.decode(v3(port = "1024", name = "x".repeat(32)))
        assertEquals(1024, decoded.port)
        assertEquals(32, decoded.displayName.length)
        assertEquals(3, decoded.version)
        assertEquals("00010203", decoded.fingerprint())
    }

    @Test
    fun `v4 rejects wrong field count and malformed port or psk`() {
        val bad = listOf(
            "4|8988|$psk|${enc("Pixel")}|${enc("ssid")}|${enc("password123")}",
            "${v4()}|extra",
            v4(port = "null"),
            v4(port = "1023"),
            v4(port = "65536"),
            v4(psk = "not base64!"),
            v4(psk = Base64.getEncoder().encodeToString(ByteArray(31))),
        )
        for (text in bad) {
            assertThrows("expected v4 rejection for '$text'", IllegalArgumentException::class.java) {
                PairingPayload.decode(text)
            }
        }
    }

    @Test
    fun `v4 rejects blank overlong and undecodable display names`() {
        val bad = listOf(
            v4(name = enc("")),
            v4(name = enc(" ")),
            v4(name = enc("a".repeat(33))),
            v4(name = "!!!not-base64url"),
        )
        for (text in bad) {
            assertThrows("expected name rejection for '$text'", IllegalArgumentException::class.java) {
                PairingPayload.decode(text)
            }
        }
    }

    @Test
    fun `v4 rejects overlong ssid and invalid base64url in ssid`() {
        assertThrows(IllegalArgumentException::class.java) {
            PairingPayload.decode(v4(ssid = enc("а".repeat(17)), password = enc("password123")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingPayload.decode(v4(ssid = "!!!", password = enc("password123")))
        }
    }

    @Test
    fun `v4 rejects too short too long and non ascii wifi passwords`() {
        val bad = listOf(
            v4(ssid = enc("Room"), password = enc("short")),
            v4(ssid = enc("Room"), password = enc("p".repeat(64))),
            v4(ssid = enc("Room"), password = enc("пароль1234")),
            v4(ssid = enc("Room"), password = "!!!"),
        )
        for (text in bad) {
            assertThrows("expected password rejection for '$text'", IllegalArgumentException::class.java) {
                PairingPayload.decode(text)
            }
        }
    }

    @Test
    fun `v4 requires ssid and password together`() {
        assertThrows(IllegalArgumentException::class.java) {
            PairingPayload.decode(v4(ssid = enc("Room")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PairingPayload.decode(v4(password = enc("password123")))
        }
    }

    @Test
    fun `v4 rejects invalid base64url overlong and malformed host address`() {
        val bad = listOf(
            v4(address = "!!!"),
            v4(address = enc("a".repeat(65))),
            v4(address = enc("example.com")),
            v4(address = enc("999.1.1.1")),
        )
        for (text in bad) {
            assertThrows("expected address rejection for '$text'", IllegalArgumentException::class.java) {
                PairingPayload.decode(text)
            }
        }
    }

    @Test
    fun `v4 accepts maximal 64 character address and boundary wifi values`() {
        val restored = PairingPayload.decode(
            v4(
                port = "65535",
                name = enc("x".repeat(32)),
                ssid = enc("а".repeat(16)),
                password = enc("p".repeat(63)),
                address = enc(" 192.168.1.1 "),
            ),
        )
        assertEquals(65535, restored.port)
        assertEquals("192.168.1.1", restored.hostAddress)
        assertEquals(63, restored.wifiPassword!!.length)
        assertTrue(restored.hasWifi)
    }

    @Test
    fun `v5 rejects wrong field count and undecodable or invalid host signing key`() {
        val validHostKey = SoftwareDeviceIdentity.publicKeyBase64()
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode(v4().replaceFirst("4|", "5|")) }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode("${v4()}|${enc(validHostKey)}|extra") }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode("${v4()}|!!!") }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode("${v4()}|${enc("not-a-key")}") }
        assertThrows(IllegalArgumentException::class.java) { PairingPayload.decode("${v4()}|${enc("A".repeat(600))}") }
    }

    @Test
    fun `v5 treats blank host signing key as absent`() {
        val decoded = PairingPayload.decode("${v4().replaceFirst("4|", "5|")}|")
        assertEquals(5, decoded.version)
        assertNull(decoded.hostSigningKey)
        assertFalse(decoded.hasWifi)
    }

    @Test
    fun `host address validation rejects leading zero octets and hostname like numbers`() {
        for (bad in listOf("01.2.3.4", "1.2.3.04", "1.2.3.4.5", "1:2:3", "example.com", "localhost")) {
            assertFalse("$bad must be rejected", PairingPayload.isValidHostAddress(bad))
        }
        for (good in listOf(" 192.168.43.1 ", "0.0.0.0", "255.255.255.255", "::", "fe80::abcd:1", "::ffff:192.168.1.1")) {
            assertTrue("$good must be accepted", PairingPayload.isValidHostAddress(good))
        }
    }

    @Test
    fun `manual host validation enforces length and hostname structure`() {
        assertFalse(PairingPayload.isValidManualHost("${"a".repeat(63)}.local"))
        assertFalse(PairingPayload.isValidManualHost("-host.local"))
        assertFalse(PairingPayload.isValidManualHost("host-.local"))
        assertFalse(PairingPayload.isValidManualHost("12345"))
        assertTrue(PairingPayload.isValidManualHost("raspberrypi.local"))
        assertTrue(PairingPayload.isValidManualHost("  ::1  "))
    }
}
