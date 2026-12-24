package dev.trainchat.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure branch coverage for discovery parsing and room subnet selection. */
class NetExtraBranchTest {
    private val psk = ByteArray(32) { it.toByte() }

    @Test
    fun `discovery parser rejects malformed query and answer shapes`() {
        assertNull(UdpDiscovery.parseQuery("TC2Q|only-two", psk))
        assertNull(UdpDiscovery.parseQuery("BAD|nonce|mac", psk))
        assertNull(UdpDiscovery.parseQuery("TC2Q|nonce|not-a-mac", psk))

        val answer = UdpDiscovery.buildAnswer(psk, "n1", "Pixel", "10.0.2.18")
        assertNull(UdpDiscovery.parseAnswer(psk, expectedNonce = null, text = answer, source = "10.0.2.18"))
        assertNull(UdpDiscovery.parseAnswer(psk, "n1", "TC2A|n1|Pixel|10.0.2.18", "10.0.2.18"))
        assertNull(UdpDiscovery.parseAnswer(psk, "n1", "BAD|n1|Pixel|10.0.2.18|mac", "10.0.2.18"))
    }

    @Test
    fun `discovery parser keeps valid query and answer round trips`() {
        val query = UdpDiscovery.buildQuery("abcd", psk)
        assertEquals("abcd", UdpDiscovery.parseQuery(query, psk))

        val truncated = "N".repeat(32)
        val full = "N".repeat(40)
        val answer = UdpDiscovery.buildAnswer(psk, "abcd", truncated, "10.0.0.5")
            .replace("|$truncated|", "|$full|")
        val parsed = UdpDiscovery.parseAnswer(psk, "abcd", answer, "10.0.0.5")
        assertEquals("10.0.0.5", parsed?.address)
        assertEquals(truncated, parsed?.name)
    }

    @Test
    fun `room interface prefers hotspot then system wifi then wlan then ethernet`() {
        val entries = listOf(
            LocalAddresses.Entry("wlan2", "192.168.9.9", 0),
            LocalAddresses.Entry("eth0", "10.0.0.5", 24),
            LocalAddresses.Entry("ap0", "192.168.49.1", 24),
            LocalAddresses.Entry("wlan1", "192.168.2.5", 24),
            LocalAddresses.Entry("wlan0", "192.168.1.5", 24),
        )

        assertEquals("ap0", RoomSubnet.roomInterface(entries, hotspot = true)?.iface)
        assertEquals("wlan1", RoomSubnet.roomInterface(entries, hotspot = false)?.iface)
        assertEquals(
            "wlan1",
            RoomSubnet.roomInterface(entries, hotspot = false, wifiInterfaceNames = setOf("wlan1"))?.iface,
        )
        val noHotspotAp = listOf(
            LocalAddresses.Entry("wlan0", "192.168.1.5", 24),
            LocalAddresses.Entry("eth0", "10.0.0.5", 24),
        )
        assertEquals("wlan0", RoomSubnet.roomInterface(noHotspotAp, hotspot = true)?.iface)
        assertEquals("wlan0", RoomSubnet.roomInterface(noHotspotAp, hotspot = false)?.iface)
        assertEquals(
            "eth0",
            RoomSubnet.roomInterface(
                listOf(LocalAddresses.Entry("eth0", "10.0.0.5", 24)),
                hotspot = false,
            )?.iface,
        )
        assertNull(
            RoomSubnet.roomInterface(
                listOf(LocalAddresses.Entry("eth0", "10.0.0.5", 24)),
                hotspot = true,
            ),
        )
        assertNull(RoomSubnet.roomInterface(emptyList(), hotspot = false))
    }

    @Test
    fun `subnet accepts only matching room address and remote prefix`() {
        val subnet = LocalAddresses.Entry("wlan0", "192.168.1.10", 24)
        assertFalse(RoomSubnet.accepts(null, "192.168.1.10", "192.168.1.42"))
        assertFalse(RoomSubnet.accepts(subnet, "192.168.1.11", "192.168.1.42"))
        assertTrue(RoomSubnet.accepts(subnet, "192.168.1.10", "192.168.1.42"))
        assertFalse(RoomSubnet.accepts(subnet, "192.168.1.10", "192.168.2.42"))
    }
}
