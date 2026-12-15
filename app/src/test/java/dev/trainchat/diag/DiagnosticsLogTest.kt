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
}
