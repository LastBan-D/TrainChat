package dev.trainchat.data

import dev.trainchat.model.ChatMessage
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyHistoryCoverageTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun readDocument(text: String, expectedRoomId: String? = null): LegacyDocument {
        val received = mutableListOf<ChatMessage>()
        val document = LegacyHistoryReader(
            json,
            ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
            expectedRoomId = expectedRoomId,
        ).readDocument { received += it }
        assertEquals(document.messageCount, received.size)
        return document
    }

    private fun readHeader(text: String, expectedRoomId: String? = null): LegacyDocument = LegacyHistoryReader(
        json,
        ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)),
        expectedRoomId = expectedRoomId,
    ).readHeaderOnly()

    private fun assertCorrupt(text: String) {
        assertThrows("expected corrupt for: $text", CiphertextCorruptedException::class.java) {
            readDocument(text)
        }
    }

    private fun unicodeEscape(hex: String): String = "\\" + "u" + hex

    private fun controlByte(code: Int): String = code.toChar().toString()

    private fun nested(depth: Int): String = "[".repeat(depth) + "1" + "]".repeat(depth)

    @Test
    fun `non object non array document start is corrupt`() {
        for (text in listOf("", "   ", "null", "123", "\"text\"", "true")) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `legacy top level array skips nested values completely`() {
        val document = readHeader("""[{"id":"old"}, 1, -2.5e1, "s", null, true, false, [], {}]""")

        assertNull(document.roomId)
        assertEquals(CURRENT_HISTORY_SCHEMA, document.schemaVersion)
        assertEquals(0, document.messageCount)
    }

    @Test
    fun `empty messages array yields zero messages`() {
        assertEquals(0, readDocument("""{"roomId":"room-a","messages":[]}""").messageCount)
        assertEquals(0, readHeader("""{"messages":[]}""").messageCount)
    }

    @Test
    fun `trailing data after document is corrupt`() {
        for (text in listOf("""{"roomId":"room-a"} garbage""", """[] {}""", """{"messages":[]} 1""")) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `duplicate known top level keys are corrupt`() {
        for (text in listOf(
            """{"roomId":"a","roomId":"b"}""",
            """{"schemaVersion":1,"schemaVersion":1}""",
            """{"messages":[],"messages":[]}""",
        )) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `unknown keys with all scalar types and strict numbers are skipped`() {
        val document = readHeader(
            """{"u1":"text","u2":-12.5e+3,"u3":0,"u4":123,"u5":true,"u6":false,"u7":null,"u8":{},"u9":[],"roomId":"room-a"}""",
        )

        assertEquals("room-a", document.roomId)
        assertEquals(CURRENT_HISTORY_SCHEMA, document.schemaVersion)
    }

    @Test
    fun `invalid strict numbers in skipped values are corrupt`() {
        for (number in listOf("01", "00", "-01", "-", "+1", "1.", "1e", "1e+", ".5", "1.2.3", "@")) {
            assertCorrupt("""{"x":$number}""")
        }
    }

    @Test
    fun `valid strict numbers with signed exponents in skipped values are accepted`() {
        assertEquals("room-a", readHeader("""{"x":1e+3,"y":-2.5E-2,"z":-0,"roomId":"room-a"}""").roomId)
    }

    @Test
    fun `negative zero schema version is unsupported`() {
        assertEquals(
            0,
            assertThrows(UnsupportedRoomHistoryException::class.java) {
                readHeader("""{"schemaVersion":-0}""")
            }.version,
        )
    }

    @Test
    fun `malformed literals in skipped values are corrupt`() {
        for (literal in listOf("truX", "trueX", "falsy", "false1", "nulL", "nullx")) {
            assertCorrupt("""{"x":$literal}""")
        }
    }

    @Test
    fun `malformed object and array structure in skipped values is corrupt`() {
        for (value in listOf(
            """{1:2}""",
            """{"a" 1}""",
            """{"a":1 "b":2}""",
            """{"a":1,}""",
            """[1 2]""",
            """[1,]""",
            """{"a":[1 2]}""",
        )) {
            assertCorrupt("""{"x":$value}""")
        }
    }

    @Test
    fun `control bytes in skipped strings are corrupt`() {
        assertCorrupt("""{"x":"a${controlByte(1)}b"}""")
        assertCorrupt("""{"a${controlByte(0x1F)}b":1}""")
    }

    @Test
    fun `invalid escapes in skipped strings are corrupt`() {
        assertCorrupt("""{"x":"\q"}""")
        assertCorrupt("""{"x":"${unicodeEscape("12G4")}"}""")
        assertCorrupt("""{"x":"${unicodeEscape("123")}"}""")
        assertCorrupt("""{"${unicodeEscape("G000")}":1}""")
    }

    @Test
    fun `all valid escapes and unicode hex ranges in skipped strings are accepted`() {
        val escapes = """\"\\\/\b\f\n\r\t${unicodeEscape("0030")}${unicodeEscape("0039")}""" +
            unicodeEscape("0061") + unicodeEscape("0066") + unicodeEscape("0041") + unicodeEscape("0046")
        val document = readHeader("""{"x":"$escapes","roomId":"room-a"}""")

        assertEquals("room-a", document.roomId)
    }

    @Test
    fun `negative and zero schema versions are unsupported rather than corrupt`() {
        assertEquals(
            -1,
            assertThrows(UnsupportedRoomHistoryException::class.java) {
                readHeader("""{"schemaVersion":-1}""")
            }.version,
        )
        assertEquals(
            0,
            assertThrows(UnsupportedRoomHistoryException::class.java) {
                readHeader("""{"schemaVersion":0}""")
            }.version,
        )
    }

    @Test
    fun `leading zero strict integers are corrupt`() {
        for (text in listOf(
            """{"schemaVersion":01}""",
            """{"schemaVersion":00}""",
            """{"schemaVersion":-01}""",
            """{"schemaVersion":012345}""",
        )) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `non digit and overflowing strict integers are corrupt`() {
        for (text in listOf(
            """{"schemaVersion":"1"}""",
            """{"schemaVersion":-}""",
            """{"schemaVersion":2147483648}""",
            """{"schemaVersion":99999999999999999999999999}""",
            """{"schemaVersion":1.5}""",
        )) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `null roomId is accepted as absent`() {
        assertNull(readHeader("""{"roomId":null}""").roomId)
        assertEquals(0, readDocument("""{"roomId":null,"messages":[]}""").messageCount)
    }

    @Test
    fun `non array or duplicate messages field is corrupt`() {
        for (text in listOf(
            """{"messages":{}}""",
            """{"messages":null}""",
            """{"messages":1}""",
            """{"messages":[],"messages":[]}""",
        )) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `malformed top level object separator is corrupt`() {
        assertCorrupt("""{"roomId":"room-a" "schemaVersion":1}""")
    }

    @Test
    fun `malformed separator after a message element is corrupt`() {
        assertCorrupt(
            """{"messages":[{"id":"a","text":"t","sentAtMillis":1,"isMine":false,"status":"Delivered"} x]}""",
        )
    }

    @Test
    fun `message objects contain numbers literals arrays and nested objects`() {
        val valid = """{"messages":[{"id":"a","text":"t","sentAtMillis":1,"isMine":false,""" +
            """"status":"Delivered","x":[[1,2],{"k":"v"},true,false,null,-1.5e2,"s"]}]}"""

        val document = readDocument(valid)
        assertEquals(1, document.messageCount)
    }

    @Test
    fun `non object message elements fail closed`() {
        for (element in listOf("[]", "[1,2]", "42", "-1e2", "\"text\"", "true", "false", "null", "truX")) {
            assertCorrupt("""{"messages":[$element]}""")
        }
    }

    @Test
    fun `malformed structures inside message objects are corrupt`() {
        for (message in listOf(
            """{"id":"a" "text":"b"}""",
            """{1:2}""",
            """{"a":1,}""",
            """{"a":1 "b":2}""",
            """[1 2]""",
            """[1,]""",
            """[{"k":1 "m":2}]""",
            """{"a":@}""",
            """{"a":01}""",
            """{"a":+1}""",
            """{"a":truX}""",
            """{"a":falsy}""",
            """{"a":nulX}""",
            """{"a":"\q"}""",
            """{"a":"${unicodeEscape("1G00")}"}""",
            """{"a":"a${controlByte(0)}b"}""",
        )) {
            assertCorrupt("""{"messages":[$message]}""")
        }
    }

    @Test
    fun `invalid unicode hex digit categories are rejected in captured strings`() {
        val badHex = listOf(
            "/000", "0/00", "00/0", "000/", " 000", "000 ",
            ":000", "0:00", "00:0", "000:", "@000", "[000", "`000",
            "G000", "0G00", "00G0", "000G", "g000", "000g", "~000",
        )
        for (hex in badHex) {
            assertCorrupt("""{"roomId":"${unicodeEscape(hex)}"}""")
            assertCorrupt("""{"messages":[{"id":"a","x":"${unicodeEscape(hex)}"}]}""")
            assertCorrupt("""{"x":"${unicodeEscape(hex)}"}""")
        }
    }

    @Test
    fun `valid escapes and unicode hex in message strings are decoded`() {
        val escaped = """quote \" slash \\ \/ \b \f \n \r \t ${unicodeEscape("0041")}${unicodeEscape("0066")}${unicodeEscape("0039")}"""
        val payload = """{"roomId":"room-a","messages":[{"id":"a","text":"$escaped",""" +
            """"sentAtMillis":1,"isMine":false,"status":"Delivered"}]}"""
        val collected = mutableListOf<ChatMessage>()
        val document = LegacyHistoryReader(json, ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8)))
            .readDocument { collected += it }

        assertEquals(1, document.messageCount)
        assertEquals("room-a", document.roomId)
        val expected = buildString {
            append("""quote " slash \ / """)
            append('\b')
            append(' ')
            append('\u000C')
            append(' ')
            append('\n')
            append(' ')
            append('\r')
            append(' ')
            append('\t')
            append(" Af9")
        }
        assertEquals(expected, collected.single().text)
    }

    @Test
    fun `truncated streams are corrupt`() {
        val truncated = listOf(
            """{"roomId":""",
            """{"roomId":"room-a""",
            """{"roomId":"room-a","schemaVersion":""",
            """{"messages":[""",
            """{"messages":[{"id":""",
            """{"messages":[{"id":"a""",
            """{"messages":[{"id":"a"}""",
            """{"messages":[{"x":"abc""",
            """{"x":"${unicodeEscape("12")}""",
            """[{"id":"a""",
        )
        for (text in truncated) {
            assertCorrupt(text)
        }
    }

    @Test
    fun `nesting depth guard rejects deep skipped and captured values`() {
        val deep = nested(70)
        assertCorrupt("""{"x":$deep}""")
        assertCorrupt("""{"messages":[{"id":"a","x":$deep}]}""")
    }

    @Test
    fun `input stream returning zero bytes between chunks still parses`() {
        val payload = """{"roomId":"room-a","messages":[{"id":"a","text":"ok","sentAtMillis":1,"isMine":false,"status":"Delivered"}]}"""
            .toByteArray(Charsets.UTF_8)
        val delegate = ByteArrayInputStream(payload)
        var zeroReturned = false
        val stream = object : InputStream() {
            override fun read(): Int = delegate.read()
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                if (!zeroReturned) {
                    zeroReturned = true
                    return 0
                }
                return delegate.read(target, offset, length)
            }
        }

        val collected = mutableListOf<ChatMessage>()
        val document = LegacyHistoryReader(json, stream).readDocument { collected += it }

        assertTrue(zeroReturned)
        assertEquals(1, document.messageCount)
        assertEquals("a", collected.single().id)
        assertEquals("room-a", document.roomId)
    }
}
