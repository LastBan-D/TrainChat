package dev.trainchat.data

import dev.trainchat.model.ChatMessage
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/**
 * Streaming parser for legacy chat history JSON.
 *
 * The authenticated legacy reader needs a streaming cipher for multi-megabyte snapshots. This
 * reader consumes plaintext without materializing the full `messages` array: each message object
 * is captured, decoded and passed to [onMessage], then released before the next record. The whole
 * stream is drained to EOF so the cipher verifies its authentication tag before success returns.
 */
@Suppress("ThrowsCount", "ComplexCondition")
internal class LegacyHistoryReader(
    private val json: Json,
    private val input: InputStream,
    private val expectedRoomId: String? = null,
) {
    private val buffer = ByteArray(BUFFER_BYTES)
    private var position = 0
    private var limit = 0
    private var eof = false
    private val scratch = ByteArrayOutputStream(512)
    private val numberScratch = ByteArrayOutputStream(64)

    fun readHeaderOnly(): LegacyDocument = parse(decodeMessages = false, onMessage = null)

    fun readDocument(onMessage: (ChatMessage) -> Unit): LegacyDocument = parse(decodeMessages = true, onMessage = onMessage)

    private fun parse(decodeMessages: Boolean, onMessage: ((ChatMessage) -> Unit)?): LegacyDocument {
        skipWhitespace()
        if (peek() == '['.code) {
            skipValue()
            finishStream()
            return LegacyDocument(roomId = null, schemaVersion = CURRENT_HISTORY_SCHEMA, messageCount = 0)
        }
        if (readByte() != '{'.code) throw corrupt()
        var roomId: String? = null
        var schemaVersion = CURRENT_HISTORY_SCHEMA
        var messageCount = 0
        var seenRoom = false
        var seenSchema = false
        var seenMessages = false
        skipWhitespace()
        if (peek() == '}'.code) {
            readByte()
        } else {
            while (true) {
                skipWhitespace()
                val key = readDecodedString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                when (key) {
                    "roomId" -> {
                        requireUnseen(seenRoom, "roomId")
                        seenRoom = true
                        roomId = readNullableString()
                        if (expectedRoomId != null && roomId != expectedRoomId) throw LegacyRoomMismatchException()
                    }
                    "schemaVersion" -> {
                        requireUnseen(seenSchema, "schemaVersion")
                        seenSchema = true
                        schemaVersion = readStrictInteger()
                    }
                    "messages" -> {
                        requireUnseen(seenMessages, "messages")
                        seenMessages = true
                        if (peek() != '['.code) throw corrupt()
                        messageCount = if (decodeMessages) {
                            readMessages(requireNotNull(onMessage))
                        } else {
                            skipValue()
                            0
                        }
                    }
                    else -> skipValue()
                }
                skipWhitespace()
                when (readByte()) {
                    ','.code -> Unit
                    '}'.code -> break
                    else -> throw corrupt()
                }
            }
        }
        finishStream()
        if (schemaVersion != CURRENT_HISTORY_SCHEMA) throw UnsupportedRoomHistoryException(schemaVersion)
        return LegacyDocument(roomId, schemaVersion, messageCount)
    }

    private fun readMessages(onMessage: (ChatMessage) -> Unit): Int {
        if (readByte() != '['.code) throw corrupt()
        skipWhitespace()
        if (peek() == ']'.code) {
            readByte()
            return 0
        }
        var count = 0
        while (true) {
            skipWhitespace()
            val raw = captureValue()
            val message = try {
                json.decodeFromString<ChatMessage>(raw)
            } catch (_: SerializationException) {
                throw corrupt("invalid legacy message")
            } catch (_: IllegalArgumentException) {
                throw corrupt("invalid legacy message")
            }
            onMessage(message)
            count++
            skipWhitespace()
            when (readByte()) {
                ','.code -> Unit
                ']'.code -> return count
                else -> throw corrupt()
            }
        }
    }

    private fun requireUnseen(seen: Boolean, key: String) {
        if (seen) throw corrupt("duplicate $key in legacy history")
    }

    private fun captureValue(): String {
        scratch.reset()
        copyValue(scratch, depth = 0)
        return scratch.toString("UTF-8")
    }

    private fun copyValue(out: ByteArrayOutputStream, depth: Int) {
        if (depth > MAX_DEPTH) throw corrupt("legacy history nesting is too deep")
        skipWhitespace()
        when (peek()) {
            '{'.code -> {
                out.write('{'.code)
                readByte()
                skipWhitespace()
                if (peek() == '}'.code) {
                    out.write('}'.code)
                    readByte()
                    return
                }
                while (true) {
                    skipWhitespace()
                    if (peek() != '"'.code) throw corrupt()
                    copyStringToken(out)
                    skipWhitespace()
                    expect(out, ':')
                    copyValue(out, depth + 1)
                    skipWhitespace()
                    when (readByte()) {
                        ','.code -> out.write(','.code)
                        '}'.code -> {
                            out.write('}'.code)
                            return
                        }
                        else -> throw corrupt()
                    }
                }
            }
            '['.code -> {
                out.write('['.code)
                readByte()
                skipWhitespace()
                if (peek() == ']'.code) {
                    out.write(']'.code)
                    readByte()
                    return
                }
                while (true) {
                    copyValue(out, depth + 1)
                    skipWhitespace()
                    when (readByte()) {
                        ','.code -> out.write(','.code)
                        ']'.code -> {
                            out.write(']'.code)
                            return
                        }
                        else -> throw corrupt()
                    }
                }
            }
            '"'.code -> copyStringToken(out)
            't'.code -> copyLiteral("true", out)
            'f'.code -> copyLiteral("false", out)
            'n'.code -> copyLiteral("null", out)
            else -> {
                val next = peek()
                if (next == '-'.code || next in '0'.code..'9'.code) {
                    copyNumber(out)
                } else {
                    throw corrupt()
                }
            }
        }
    }

    private fun copyNumber(out: ByteArrayOutputStream) {
        skipWhitespace()
        numberScratch.reset()
        while (true) {
            val byte = peek()
            if (!byte.isNumberByte()) break
            readByte()
            numberScratch.write(byte)
            out.write(byte)
        }
        validateNumber(numberScratch.toString("US-ASCII"))
    }

    private fun validateNumber(token: String) {
        if (!NUMBER.matches(token)) throw corrupt("invalid number in legacy history")
    }

    private fun copyLiteral(literal: String, out: ByteArrayOutputStream) {
        for (char in literal) {
            val byte = readByte()
            if (byte != char.code) throw corrupt()
            out.write(byte)
        }
    }

    private fun skipValue() {
        skipValue(depth = 0)
    }

    private fun skipValue(depth: Int) {
        if (depth > MAX_DEPTH) throw corrupt("legacy history nesting is too deep")
        skipWhitespace()
        when (peek()) {
            '{'.code -> {
                readByte()
                skipWhitespace()
                if (peek() == '}'.code) {
                    readByte()
                    return
                }
                while (true) {
                    skipWhitespace()
                    if (peek() != '"'.code) throw corrupt()
                    scanString()
                    skipWhitespace()
                    expect(':')
                    skipValue(depth + 1)
                    skipWhitespace()
                    when (readByte()) {
                        ','.code -> Unit
                        '}'.code -> return
                        else -> throw corrupt()
                    }
                }
            }
            '['.code -> {
                readByte()
                skipWhitespace()
                if (peek() == ']'.code) {
                    readByte()
                    return
                }
                while (true) {
                    skipValue(depth + 1)
                    skipWhitespace()
                    when (readByte()) {
                        ','.code -> Unit
                        ']'.code -> return
                        else -> throw corrupt()
                    }
                }
            }
            '"'.code -> scanString()
            't'.code -> skipLiteral("true")
            'f'.code -> skipLiteral("false")
            'n'.code -> skipLiteral("null")
            else -> {
                val byte = peek()
                if (byte == '-'.code || byte in '0'.code..'9'.code) skipNumberStrict() else throw corrupt()
            }
        }
    }

    private fun skipNumberStrict() {
        numberScratch.reset()
        skipWhitespace()
        while (true) {
            val byte = peek()
            if (!byte.isNumberByte()) break
            readByte()
            numberScratch.write(byte)
        }
        validateNumber(numberScratch.toString("US-ASCII"))
    }

    private fun Int.isNumberByte(): Boolean = this == '-'.code ||
        this == '+'.code ||
        this == '.'.code ||
        this == 'e'.code ||
        this == 'E'.code ||
        this in '0'.code..'9'.code

    private fun skipLiteral(literal: String) {
        for (char in literal) {
            if (readByte() != char.code) throw corrupt()
        }
    }

    private fun readNullableString(): String? {
        skipWhitespace()
        if (peek() == 'n'.code) {
            skipLiteral("null")
            return null
        }
        return readDecodedString()
    }

    private fun readDecodedString(): String {
        skipWhitespace()
        scratch.reset()
        copyStringToken(scratch)
        val token = scratch.toString("UTF-8")
        return try {
            json.decodeFromString<String>(token)
        } catch (_: SerializationException) {
            throw corrupt()
        } catch (_: IllegalArgumentException) {
            throw corrupt()
        }
    }

    private fun copyStringToken(out: ByteArrayOutputStream) {
        expect('"')
        out.write('"'.code)
        while (true) {
            val byte = readRequired()
            if (byte == '"'.code) {
                out.write(byte)
                return
            }
            if (byte == '\\'.code) {
                out.write(byte)
                val escaped = readRequired()
                out.write(escaped)
                when (escaped) {
                    '"'.code, '\\'.code, '/'.code, 'b'.code, 'f'.code, 'n'.code, 'r'.code, 't'.code -> Unit
                    'u'.code -> repeat(4) {
                        val hex = readRequired()
                        if (hex !in '0'.code..'9'.code && hex !in 'a'.code..'f'.code && hex !in 'A'.code..'F'.code) {
                            throw corrupt()
                        }
                        out.write(hex)
                    }
                    else -> throw corrupt("invalid escape in legacy history")
                }
            } else if (byte < 0x20) {
                throw corrupt()
            } else {
                out.write(byte)
            }
        }
    }

    private fun scanString() {
        expect('"')
        while (true) {
            val byte = readRequired()
            when {
                byte == '"'.code -> return
                byte == '\\'.code -> {
                    val escaped = readRequired()
                    when (escaped) {
                        '"'.code, '\\'.code, '/'.code, 'b'.code, 'f'.code, 'n'.code, 'r'.code, 't'.code -> Unit
                        'u'.code -> repeat(4) {
                            val hex = readRequired()
                            if (hex !in '0'.code..'9'.code && hex !in 'a'.code..'f'.code && hex !in 'A'.code..'F'.code) {
                                throw corrupt()
                            }
                        }
                        else -> throw corrupt("invalid escape in legacy history")
                    }
                }
                byte < 0x20 -> throw corrupt()
            }
        }
    }

    private fun readStrictInteger(): Int {
        skipWhitespace()
        scratch.reset()
        if (peek() == '-'.code) scratch.write(readByte())
        if (peek() in '0'.code..'9'.code) {
            val first = readByte()
            scratch.write(first)
            if (first == '0'.code && peek() in '0'.code..'9'.code) throw corrupt("invalid integer in legacy history")
            while (peek() in '0'.code..'9'.code) scratch.write(readByte())
        } else {
            throw corrupt("invalid integer in legacy history")
        }
        return scratch.toString("US-ASCII").toIntOrNull() ?: throw corrupt("invalid integer in legacy history")
    }

    private fun finishStream() {
        skipWhitespace()
        if (peek() != -1) throw corrupt("trailing data in legacy history")
    }

    private fun expect(expected: Char) {
        if (readByte() != expected.code) throw corrupt()
    }

    private fun expect(out: ByteArrayOutputStream, expected: Char) {
        expect(expected)
        out.write(expected.code)
    }

    private fun skipWhitespace() {
        while (true) {
            val byte = peek()
            if (byte == ' '.code || byte == '\n'.code || byte == '\r'.code || byte == '\t'.code) {
                readByte()
            } else {
                return
            }
        }
    }

    private fun readRequired(): Int {
        val byte = readByte()
        if (byte < 0) throw corrupt()
        return byte
    }

    private fun readByte(): Int {
        val byte = peek()
        if (byte >= 0) position++
        return byte
    }

    private fun peek(): Int {
        if (position >= limit) {
            if (!fill()) return -1
        }
        return buffer[position].toInt() and 0xFF
    }

    private fun fill(): Boolean {
        if (eof) return false
        while (true) {
            val read = input.read(buffer)
            if (read < 0) {
                eof = true
                position = 0
                limit = 0
                return false
            }
            if (read > 0) {
                position = 0
                limit = read
                return true
            }
        }
    }

    private fun corrupt(message: String = "invalid legacy history"): CiphertextCorruptedException = CiphertextCorruptedException(message)

    private companion object {
        const val BUFFER_BYTES = 16 * 1024
        const val MAX_DEPTH = 64
        val NUMBER = Regex("""-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?""")
    }
}

internal data class LegacyDocument(
    val roomId: String?,
    val schemaVersion: Int,
    val messageCount: Int,
)

internal class LegacyRoomMismatchException : Exception("legacy history belongs to another room")

internal class StagingFailureException(cause: Throwable) : Exception(cause)
