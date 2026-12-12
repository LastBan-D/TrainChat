package dev.trainchat.net

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Гость обслуживается, только если он в подсети комнаты. */
class RoomSubnetTest {

    @Test
    fun `same subnet matches`() {
        assertTrue(RoomSubnet.matches("192.168.49.1", 24, "192.168.49.42"))
        assertTrue(RoomSubnet.matches("10.0.0.1", 16, "10.0.200.7"))
        assertTrue(RoomSubnet.matches("127.0.0.1", 32, "127.0.0.1"))
    }

    @Test
    fun `other subnet is rejected`() {
        assertFalse(RoomSubnet.matches("192.168.49.1", 24, "192.168.50.42"))
        assertFalse(RoomSubnet.matches("10.0.0.1", 24, "10.0.1.7"))
        assertFalse(RoomSubnet.matches("127.0.0.1", 32, "127.0.0.2"))
    }

    @Test
    fun `garbage input does not match`() {
        assertFalse(RoomSubnet.matches("не адрес", 24, "192.168.49.42"))
        assertFalse(RoomSubnet.matches("192.168.49.1", 0, "192.168.49.42"))
        assertFalse(RoomSubnet.matches("192.168.49.1", 33, "192.168.49.42"))
    }
}
