package dev.trainchat.ui.screens

import android.util.Base64
import dev.trainchat.data.RoomHistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Регрессия прогона 12.12: R1 → R2 → R3 с одним и тем же собеседником
 * должны оставаться тремя строками с разными ключами комнат.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecentRoomsTest {

    private fun entry(
        id: String,
        pskByte: Int,
        name: String = "sdk_gphone64_x86_64",
        wasHost: Boolean = false,
        at: Long,
    ) = RoomHistoryEntry(
        id = id,
        peerName = name,
        displayName = "Комната $id",
        hostAddress = "192.168.1.10",
        port = 8988,
        pskBase64 = Base64.encodeToString(ByteArray(32) { pskByte.toByte() }, Base64.NO_WRAP),
        wifiSsid = null,
        wifiPassword = null,
        lastConnectedAt = at,
        wasHost = wasHost,
    )

    @Test
    fun `three rooms with same peer are three rows`() {
        val rows = buildRecentRoomRows(
            listOf(
                entry("r1", pskByte = 1, at = 100),
                entry("r2", pskByte = 2, at = 200),
                entry("r3", pskByte = 3, at = 300),
            ),
        )

        assertEquals(3, rows.size)
        assertEquals(listOf("r3", "r2", "r1"), rows.map { it.entry.id })
        assertEquals(3, rows.mapNotNull { it.roomKey }.distinct().size)
    }

    @Test
    fun `rows keep same-name rooms distinguishable`() {
        val rows = buildRecentRoomRows(
            listOf(
                entry("r1", pskByte = 1, at = 100),
                entry("r2", pskByte = 2, at = 200),
            ),
        )

        assertEquals(rows[0].title, rows[1].title)
        assertNotEquals(rows[0].roomKey, rows[1].roomKey)
    }

    @Test
    fun `host and guest records of one room collapse to the freshest`() {
        val rows = buildRecentRoomRows(
            listOf(
                entry("host", pskByte = 7, wasHost = true, at = 100),
                entry("guest", pskByte = 7, wasHost = false, at = 200),
            ),
        )

        assertEquals(1, rows.size)
        assertEquals("guest", rows.single().entry.id)
        assertEquals(false, rows.single().entry.wasHost)
    }

    @Test
    fun `broken psk does not crash row building`() {
        val broken = entry("bad", pskByte = 1, at = 1).copy(pskBase64 = "!!!")
        val valid = entry("ok", pskByte = 1, at = 2)
        val rows = buildRecentRoomRows(listOf(broken, valid))

        assertEquals(2, rows.size)
        assertNull(rows.single { it.entry.id == "bad" }.roomKey)
        assertEquals(buildRecentRoomRows(listOf(valid)).single(), rows.single { it.entry.id == "ok" })
    }
}
