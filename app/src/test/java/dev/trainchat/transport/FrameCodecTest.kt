package dev.trainchat.transport

import java.io.ByteArrayInputStream
import java.io.EOFException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class FrameCodecTest {

    @Test
    fun `encode adds big endian length`() {
        val framed = FrameCodec.encode(byteArrayOf(1, 2, 3))

        assertArrayEquals(byteArrayOf(0, 3, 1, 2, 3), framed)
    }

    @Test
    fun `decode returns payload`() {
        val payload = FrameCodec.decode(byteArrayOf(0, 2, 9, 8))

        assertArrayEquals(byteArrayOf(9, 8), payload)
    }

    @Test
    fun `reader parses several frames`() {
        val stream = ByteArrayInputStream(
            FrameCodec.encode("one".toByteArray()) +
                FrameCodec.encode("two".toByteArray()),
        )
        val reader = FrameReader(stream)

        assertEquals("one", String(reader.readFrame()!!))
        assertEquals("two", String(reader.readFrame()!!))
        assertNull(reader.readFrame())
    }

    @Test
    fun `reader supports empty payload`() {
        val reader = FrameReader(ByteArrayInputStream(FrameCodec.encode(ByteArray(0))))

        assertEquals(0, reader.readFrame()!!.size)
    }

    @Test
    fun `reader handles stream one byte at a time`() {
        val framed = FrameCodec.encode("hello".toByteArray()) + FrameCodec.encode(ByteArray(0))
        val input = object : java.io.InputStream() {
            private var index = 0
            override fun read(): Int = if (index < framed.size) {
                framed[index++].toInt() and 0xFF
            } else {
                -1
            }
        }
        val reader = FrameReader(input)

        assertEquals("hello", String(reader.readFrame()!!))
        assertEquals(0, reader.readFrame()!!.size)
        assertNull(reader.readFrame())
    }

    @Test
    fun `truncated frame is an error`() {
        val reader = FrameReader(ByteArrayInputStream(byteArrayOf(0, 5, 1, 2)))

        val headers = mutableListOf<Int>()
        assertThrows(EOFException::class.java) { reader.readFrame { headers.add(it) } }
        assertEquals(listOf(5), headers)
    }

    @Test
    fun `oversized frame is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            FrameCodec.encode(ByteArray(FrameCodec.MAX_PAYLOAD_SIZE + 1))
        }
    }
}
