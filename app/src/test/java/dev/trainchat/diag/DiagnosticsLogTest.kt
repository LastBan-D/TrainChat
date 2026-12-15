package dev.trainchat.diag

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticsLogTest {

    @After
    fun clearLog() {
        DiagnosticsLog.clear()
    }

    @Test
    fun addMasksAddressesAndLabeledDeviceValues() {
        DiagnosticsLog.clear()
        DiagnosticsLog.add("host=LivingRoom, SSID=HomeWiFi, address=192.168.1.25, mac=aa:bb:cc:dd:ee:ff")

        val line = DiagnosticsLog.entries.value.single()
        assertTrue(line.contains("host=[скрыто]"))
        assertTrue(line.contains("SSID=[скрыто]"))
        assertTrue(line.contains("192.168.1.25").not())
        assertTrue(line.contains("aa:bb:cc:dd:ee:ff").not())
        assertFalse(line.contains("LivingRoom"))
        assertFalse(line.contains("HomeWiFi"))
    }

    @Test
    fun addMasksIpv6Addresses() {
        DiagnosticsLog.clear()
        DiagnosticsLog.add("peer fe80::1%wlan0, mapped ::ffff:192.168.1.25, full 2001:db8:85a3::8a2e:370:7334")

        val line = DiagnosticsLog.entries.value.single()
        assertFalse("fe80::1", line.contains("fe80::1"))
        assertFalse("::ffff:192.168.1.25", line.contains("::ffff:192.168.1.25"))
        assertFalse("2001:db8:85a3::8a2e:370:7334", line.contains("2001:db8:85a3::8a2e:370:7334"))
        assertTrue(line.contains("[IP]"))
    }
}
