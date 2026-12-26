package dev.trainchat.data

import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.ByteArrayInputStream
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyHistoryParserTest {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `streaming reader parses wrapper and messages incrementally`() {
        val messages = listOf(
            ChatMessage(
                id = "a",
                text = """quote " and slash \ and unicode ☺""",
                sentAtMillis = 1000,
                isMine = false,
                status = MessageStatus.Delivered,
                imageBase64 = "photo-data",
                senderId = "peer",
            ),
            ChatMessage(id = "b", text = "second", sentAtMillis = 2000, isMine = true, status = MessageStatus.Sent),
        )
        val payload = """
            { "extra": {"nested": [1, true, null, "x"]}, "messages": ${json.encodeToString(ListSerializer(ChatMessage.serializer()), messages)},
              "roomId": "room-a", "schemaVersion": 1 }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val reader = LegacyHistoryReader(json, ByteArrayInputStream(payload))
        val header = reader.readHeaderOnly()
        assertEquals("room-a", header.roomId)
        assertEquals(CURRENT_HISTORY_SCHEMA, header.schemaVersion)

        val collected = mutableListOf<ChatMessage>()
        val document = LegacyHistoryReader(json, ByteArrayInputStream(payload), expectedRoomId = "room-a")
            .readDocument { collected += it }
        assertEquals(2, document.messageCount)
        assertEquals(messages, collected)
    }

    @Test
    fun `missing fields use defaults and legacy top-level array has no room`() {
        val defaults = LegacyHistoryReader(json, ByteArrayInputStream("{}".toByteArray())).readHeaderOnly()
        assertNull(defaults.roomId)
        assertEquals(CURRENT_HISTORY_SCHEMA, defaults.schemaVersion)
        assertFalse(defaults.roomId == "room-a")
        val empty = mutableListOf<ChatMessage>()
        assertEquals(0, LegacyHistoryReader(json, ByteArrayInputStream("{}".toByteArray())).readDocument { empty += it }.messageCount)
        assertEquals(emptyList<ChatMessage>(), empty)

        val arrayBytes = """[{"id":"old","text":"no room","sentAtMillis":1,"isMine":false,"status":"Delivered"}]"""
            .toByteArray(Charsets.UTF_8)
        val legacy = LegacyHistoryReader(json, ByteArrayInputStream(arrayBytes)).readHeaderOnly()
        assertNull(legacy.roomId)
        assertFalse(legacy.roomId == "room-a")
    }

    @Test
    fun `future schema and escaped room identifiers are handled`() {
        val escaped = """{"roomId":"room-\u0061","schemaVersion":1,"messages":[]}""".toByteArray()
        assertEquals("room-a", LegacyHistoryReader(json, ByteArrayInputStream(escaped)).readHeaderOnly().roomId)
        val future = """{"roomId":"room-a","messages":[],"schemaVersion":77}""".toByteArray()
        val error = assertThrows(UnsupportedRoomHistoryException::class.java) {
            LegacyHistoryReader(json, ByteArrayInputStream(future)).readHeaderOnly()
        }
        assertEquals(77, error.version)
        val mismatch = """{"roomId":"room-b","messages":[]}""".toByteArray()
        assertThrows(LegacyRoomMismatchException::class.java) {
            LegacyHistoryReader(json, ByteArrayInputStream(mismatch), expectedRoomId = "room-a").readHeaderOnly()
        }
    }

    @Test
    fun `malformed wrapper and message elements fail closed`() {
        val invalid = listOf(
            """{"roomId":"room-a","schemaVersion":1,"messages":[}""",
            """{"roomId":"room-a","schemaVersion":1.5,"messages":[]}""",
            """{"roomId":5,"messages":[]}""",
            """{"messages":{}}""",
            """{"roomId":"room-a"} trailing""",
            """{"unknown":"\x"}""",
            """{"roomId":"room-a","messages":[{"bad":true}]}""",
            """{"roomId":"room-a","messages":[{"sentAtMillis":01}]}""",
        )
        for (text in invalid) {
            assertThrows(CiphertextCorruptedException::class.java) {
                val collected = mutableListOf<ChatMessage>()
                LegacyHistoryReader(json, ByteArrayInputStream(text.toByteArray())).readDocument { collected += it }
            }
        }
        val validHeader = LegacyHistoryReader(json, ByteArrayInputStream("""{"roomId":"room-a"}""".toByteArray())).readHeaderOnly()
        assertTrue(validHeader.roomId == "room-a")
    }
}
