package dev.trainchat.diag

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsLogTest {

    @After
    fun clearLog() {
        DiagnosticsLog.clear()
    }

    @Test
    fun timestampsFollowTimezoneChanges() {
        val original = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val first = masked("one").take(2).toInt()
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT+05:00"))
            val second = masked("two").take(2).toInt()
            assertTrue((second - first + 24) % 24 in 5..6)
        } finally {
            java.util.TimeZone.setDefault(original)
        }
    }

    private fun masked(message: String): String {
        DiagnosticsLog.clear()
        DiagnosticsLog.add(message)
        return DiagnosticsLog.entries.value.single()
    }

    @Test
    fun addMasksAddressesAndLabeledDeviceValues() {
        val line = masked("host=LivingRoom, SSID=HomeWiFi, address=192.168.1.25, mac=aa:bb:cc:dd:ee:ff")

        assertTrue(line.contains("host=[скрыто]"))
        assertTrue(line.contains("SSID=[скрыто]"))
        assertFalse(line.contains("192.168.1.25"))
        assertFalse(line.contains("aa:bb:cc:dd:ee:ff"))
        assertFalse(line.contains("LivingRoom"))
        assertFalse(line.contains("HomeWiFi"))
    }

    @Test
    fun diag01PlainIpv4IsMasked() {
        val line = masked("connect 10.0.2.15")

        assertFalse(line.contains("10.0.2.15"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag02Ipv4WithPortIsMasked() {
        val line = masked("connect 10.0.2.15:8988")

        assertFalse(line.contains("10.0.2.15"))
        assertTrue(line.contains("[IP]:8988"))
    }

    @Test
    fun diag03FullIpv6IsMasked() {
        val line = masked("peer 2001:0db8:85a3:0000:0000:8a2e:0370:7334")

        assertFalse(line.contains("2001:0db8"))
        assertFalse(line.contains("0370:7334"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag04CompressedIpv6IsMasked() {
        val line = masked("peer fe80::1")

        assertFalse(line.contains("fe80::1"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag05Ipv6WithMacLikeGroupsIsMaskedWhole() {
        val line = masked("peer 2001:db8:aa:bb:cc:dd:ee:ff")

        assertFalse("prefix must not survive", line.contains("2001:db8"))
        assertFalse("MAC-like groups must not survive", line.contains("aa:bb"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag06LinkLocalWithZoneIdHidesTheInterface() {
        val line = masked("peer fe80::1%wlan0")

        assertFalse(line.contains("fe80::1"))
        assertFalse("interface name must not survive", line.contains("wlan0"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag07Ipv4MappedIpv6IsMaskedWhole() {
        val line = masked("mapped ::ffff:192.168.1.5")

        assertFalse(line.contains("192.168.1.5"))
        assertFalse(line.contains("::ffff"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag08MacIsMaskedInAnyCase() {
        val line = masked("macs AA:BB:CC:DD:EE:FF and aa:bb:cc:dd:ee:ff")

        assertFalse(line.contains("AA:BB:CC:DD:EE:FF"))
        assertFalse(line.contains("aa:bb:cc:dd:ee:ff"))
        assertEquals(2, Regex("\\[MAC]").findAll(line).count())
    }

    @Test
    fun diag09SeveralAddressesInOneLineAreMasked() {
        val line = masked("from 10.0.0.1 to [2001:db8::5]:8988 via aa:bb:cc:dd:ee:ff")

        assertFalse(line.contains("10.0.0.1"))
        assertFalse(line.contains("2001:db8"))
        assertFalse(line.contains("aa:bb:cc:dd:ee:ff"))
        assertTrue(line.contains("[IP]"))
        assertTrue(line.contains("[MAC]"))
    }

    @Test
    fun diag10AddressInsideExceptionTextIsMasked() {
        val line = masked("java.net.ConnectException: failed to connect to /192.168.1.5")

        assertFalse(line.contains("192.168.1.5"))
        assertTrue(line.contains("[IP]"))
    }

    @Test
    fun diag11SsidAndNamesWithSpacesAndQuotesAreMasked() {
        val line = masked("SSID=\"My Home\", host='Living room', device=Pixel 8")

        assertFalse(line.contains("My Home"))
        assertFalse(line.contains("Living room"))
        assertFalse(line.contains("Pixel 8"))
        assertTrue(line.contains("[скрыто]"))
    }

    @Test
    fun diag12OrdinaryLineStaysUseful() {
        val message = "хост: комната создана, порт 8988, попытка 2"

        assertTrue(masked(message).endsWith(message))
    }

    @Test(timeout = 5_000)
    fun diag13LongInvalidInputDoesNotHang() {
        val hostile = "a1:".repeat(20_000) + "::"

        val line = masked(hostile)

        assertTrue(line.isNotEmpty())
    }

    @Test
    fun diag14ExportedTextContainsOnlyMaskedData() {
        DiagnosticsLog.clear()
        DiagnosticsLog.add("peer 2001:db8:aa:bb:cc:dd:ee:ff at 192.168.1.25")
        val exported = DiagnosticsLog.asText()

        assertFalse(exported.contains("2001:db8"))
        assertFalse(exported.contains("192.168.1.25"))
        assertTrue(exported.contains("[IP]"))
    }

    @Test
    fun failureLoggingKeepsTypeAndContextButDropsExceptionText() {
        DiagnosticsLog.clear()

        DiagnosticsLog.addFailure("connection failed", IllegalStateException("SSID=PrivateRoom at 192.168.1.25"))

        val exported = DiagnosticsLog.asText()
        assertTrue(exported.contains("connection failed (IllegalStateException)"))
        assertFalse(exported.contains("PrivateRoom"))
        assertFalse(exported.contains("192.168.1.25"))
    }
}
