package dev.trainchat.net

import dev.trainchat.crypto.RoomId
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleServiceTest {
    private val room = RoomId.signingIdOfPsk(ByteArray(32) { 7 })

    @Test
    fun rediscoveryReadsEveryDynamicChannel() {
        val filter = BleService.id(room, 128)
        for (psm in 128..255) {
            val service = BleService.id(room, psm)
            assertEquals(filter.mostSignificantBits, service.mostSignificantBits)
            assertEquals(filter.leastSignificantBits and -256L, service.leastSignificantBits and -256L)
            assertEquals(psm, BleService.channel(room, UUID.fromString(service.toString())))
        }
    }

    @Test
    fun rejectsOtherRoomsAndReservedChannels() {
        val service = BleService.id(room, 255)
        assertNull(BleService.channel(RoomId.signingIdOfPsk(ByteArray(32)), service))
        assertNull(BleService.channel(room, UUID(service.mostSignificantBits, service.leastSignificantBits and -129L)))
    }
}
