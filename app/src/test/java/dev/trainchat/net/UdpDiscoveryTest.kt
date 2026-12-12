package dev.trainchat.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class UdpDiscoveryTest {

    private val psk = ByteArray(32) { it.toByte() }

    @Test
    fun `answer verifies for the same nonce and source address`() {
        val answer = UdpDiscovery.buildAnswer(psk, "n1", "Pixel", "10.0.2.18")
        val host = UdpDiscovery.parseAnswer(psk, "n1", answer, "10.0.2.18")
        assertNotNull(host)
        assertEquals("10.0.2.18", host!!.address)
        assertEquals("Pixel", host.name)
    }

    @Test
    fun `replayed answer from another address is rejected`() {
        val answer = UdpDiscovery.buildAnswer(psk, "n1", "Pixel", "10.0.2.18")
        // Тот же MAC, но пакет пришёл с адреса атакующего.
        assertNull(UdpDiscovery.parseAnswer(psk, "n1", answer, "10.0.2.99"))
    }

    @Test
    fun `answer with wrong nonce is rejected`() {
        val answer = UdpDiscovery.buildAnswer(psk, "n1", "Pixel", "10.0.2.18")
        assertNull(UdpDiscovery.parseAnswer(psk, "n2", answer, "10.0.2.18"))
    }

    @Test
    fun `answer with wrong key is rejected`() {
        val answer = UdpDiscovery.buildAnswer(psk, "n1", "Pixel", "10.0.2.18")
        val other = ByteArray(32) { (it + 1).toByte() }
        assertNull(UdpDiscovery.parseAnswer(other, "n1", answer, "10.0.2.18"))
    }

    @Test
    fun `tampered address inside answer is rejected`() {
        val answer = UdpDiscovery.buildAnswer(psk, "n1", "Pixel", "10.0.2.18")
        val tampered = answer.replace("10.0.2.18", "10.0.2.99")
        assertNull(UdpDiscovery.parseAnswer(psk, "n1", tampered, "10.0.2.99"))
    }

    @Test
    fun `legacy unauthenticated query is not answered`() {
        assertNull(UdpDiscovery.parseQuery("TRAINCHAT_DISCOVER", psk))
    }

    @Test
    fun `query round trip keeps the nonce`() {
        val pskBytes = ByteArray(32) { 7 }
        val query = UdpDiscovery.buildQuery("abcd1234", pskBytes)
        assertEquals("abcd1234", UdpDiscovery.parseQuery(query, pskBytes))
    }
}
