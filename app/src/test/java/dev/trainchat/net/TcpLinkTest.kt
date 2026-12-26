package dev.trainchat.net

import dev.trainchat.transport.FrameCodec
import dev.trainchat.transport.FrameReader
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Поведение чтения кадров поверх TCP под handshake-таймаутами.
 *
 * Сценарии детерминированы: управляемый InputStream сообщает, когда чтение
 * действительно началось, и отдаёт заранее заданные действия (байты,
 * таймауты, EOF, ошибка), поэтому тесты не зависят от планировщика и sleep.
 */
class TcpLinkTest {

    // --- TCP-01..TCP-05: восстановление частично прочитанного кадра ---

    @Test
    fun `TCP-01 timeout before the first header byte resumes the frame`() {
        val payload = "first".toByteArray()
        val (reader, _) = resumingReader(Wire.Timeout, Wire.Deliver(FrameCodec.encode(payload)))

        assertEquals("first", String(reader.readFrame()!!))
    }

    @Test
    fun `TCP-02 timeout between the first and second header byte resumes the frame`() {
        val payload = "second".toByteArray()
        val framed = FrameCodec.encode(payload)
        val (reader, _) = resumingReader(
            Wire.Deliver(framed.copyOfRange(0, 1)),
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(1, framed.size)),
        )

        assertEquals("second", String(reader.readFrame()!!))
    }

    @Test
    fun `TCP-03 timeout after part of the payload resumes the frame`() {
        val payload = ByteArray(64) { (it + 1).toByte() }
        val framed = FrameCodec.encode(payload)
        val (reader, _) = resumingReader(
            Wire.Deliver(framed.copyOfRange(0, 2)),
            Wire.Deliver(framed.copyOfRange(2, 30)),
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(30, framed.size)),
        )

        assertArrayEquals(payload, reader.readFrame()!!)
    }

    @Test
    fun `TCP-04 several consecutive timeouts keep the partial frame`() {
        val payload = "many timeouts".toByteArray()
        val framed = FrameCodec.encode(payload)
        val (reader, _) = resumingReader(
            Wire.Deliver(framed.copyOfRange(0, 1)),
            Wire.Timeout,
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(1, 5)),
            Wire.Timeout,
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(5, framed.size)),
        )

        assertEquals("many timeouts", String(reader.readFrame()!!))
    }

    @Test
    fun `TCP-05 several frames are intact after a recovered read`() {
        val first = "recovered".toByteArray()
        val second = "next".toByteArray()
        val third = ByteArray(300) { it.toByte() }
        val framed = FrameCodec.encode(first)
        val (reader, _) = resumingReader(
            Wire.Deliver(framed.copyOfRange(0, 3)),
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(3, framed.size)),
            Wire.Deliver(FrameCodec.encode(second)),
            Wire.Deliver(FrameCodec.encode(third)),
        )

        assertEquals("recovered", String(reader.readFrame()!!))
        assertEquals("next", String(reader.readFrame()!!))
        assertArrayEquals(third, reader.readFrame()!!)
        assertNull(reader.readFrame())
    }

    // --- TCP-06: действующий handshake-таймаут по-прежнему завершает чтение ---

    @Test
    fun `TCP-06 an active handshake timeout still ends the link`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = FakeSocket(ScriptedInputStream(Wire.BlockingTimeout(started, release)))
        val link = TcpLink(socket, firstFrameReadTimeoutMs = 2_000)

        assertTrue(started.await(5, TimeUnit.SECONDS))
        release.countDown()

        assertNull(withTimeout(5_000) { link.incoming.firstOrNull() })
        assertTrue(socket.readTimeoutMs == 2_000)
    }

    // --- TCP-07..TCP-09: EOF на разных границах кадра ---

    @Test
    fun `TCP-07 EOF on a frame boundary is a clean end`() {
        val (reader, _) = resumingReader(Wire.End)

        assertNull(reader.readFrame())
    }

    @Test
    fun `TCP-08 EOF inside the header is an error`() {
        val (reader, _) = resumingReader(Wire.Deliver(byteArrayOf(0)), Wire.End)

        assertThrows(EOFException::class.java) { reader.readFrame() }
    }

    @Test
    fun `TCP-09 EOF inside the payload is an error`() {
        val framed = FrameCodec.encode("truncated".toByteArray())
        val (reader, _) = resumingReader(
            Wire.Deliver(framed.copyOfRange(0, 4)),
            Wire.End,
        )

        assertThrows(EOFException::class.java) { reader.readFrame() }
    }

    // --- TCP-10: закрытие соединения во время блокирующего чтения ---

    @Test
    fun `TCP-10 a closed connection while blocked ends the link`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = FakeSocket(
            ScriptedInputStream(
                Wire.BlockingFailure(started, release, SocketException("Socket closed")),
            ),
        )
        val link = TcpLink(socket)

        assertTrue(started.await(5, TimeUnit.SECONDS))
        release.countDown()

        assertNull(withTimeout(5_000) { link.incoming.firstOrNull() })
    }

    @Test
    fun `TCP-10 a closed connection while blocked is not retried`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stream = ScriptedInputStream(
            Wire.BlockingFailure(started, release, SocketException("Socket closed")),
        )
        val reader = FrameReader(DeadlineLiftedInputStream(stream) { 0 })

        Thread {
            started.await(5, TimeUnit.SECONDS)
            release.countDown()
        }.apply { isDaemon = true }.start()

        assertThrows(SocketException::class.java) { reader.readFrame() }
    }

    // --- TCP-11: максимально допустимый кадр ---

    @Test
    fun `TCP-11 the maximum payload size is read intact`() {
        val payload = ByteArray(FrameCodec.MAX_PAYLOAD_SIZE) { (it * 31).toByte() }
        val framed = FrameCodec.encode(payload)
        val (reader, _) = resumingReader(
            Wire.Deliver(framed.copyOfRange(0, 1)),
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(1, 10_000)),
            Wire.Timeout,
            Wire.Deliver(framed.copyOfRange(10_000, framed.size)),
        )

        assertArrayEquals(payload, reader.readFrame()!!)
    }

    // --- TCP-12: отсутствие повторной доставки ---

    @Test
    fun `TCP-12 a recovered frame is delivered exactly once in order`() {
        val payloads = listOf("one", "two", "three").map { it.toByteArray() }
        val framed = payloads.map(FrameCodec::encode)
        val (reader, _) = resumingReader(
            Wire.Deliver(framed[0].copyOfRange(0, 2)),
            Wire.Timeout,
            Wire.Deliver(framed[0].copyOfRange(2, framed[0].size)),
            Wire.Deliver(framed[1]),
            Wire.Timeout,
            Wire.Deliver(framed[2]),
        )

        assertEquals(listOf("one", "two", "three"), payloads.indices.map { String(reader.readFrame()!!) })
        assertNull(reader.readFrame())
    }

    // --- P2-04: детерминированная синхронизация начала чтения ---

    @Test
    fun `a read blocked before the deadline is lifted resumes ten times without sleeps`() = runBlocking {
        repeat(10) { attempt ->
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val timeoutMs = AtomicInteger(2_000)
            val payload = "late-$attempt".toByteArray()
            val stream = ScriptedInputStream(
                Wire.BlockingTimeout(started, release),
                Wire.Deliver(FrameCodec.encode(payload)),
            )
            val reader = FrameReader(DeadlineLiftedInputStream(stream) { timeoutMs.get() })
            val reading = async(Dispatchers.IO) { reader.readFrame() }

            assertTrue("read did not start on attempt $attempt", started.await(5, TimeUnit.SECONDS))
            timeoutMs.set(0)
            release.countDown()

            assertEquals(String(payload), String(reading.await()!!))
        }
    }

    @Test
    fun `a lifted deadline resumes a blocked read on the link`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = FakeSocket(
            ScriptedInputStream(
                Wire.BlockingTimeout(started, release),
                Wire.Deliver(FrameCodec.encode("late".toByteArray())),
            ),
        )
        val link = TcpLink(socket, firstFrameReadTimeoutMs = 2_000)
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            link.setReadTimeout(0)
            release.countDown()

            assertEquals("late", String(withTimeout(5_000) { link.incoming.first() }))
        } finally {
            link.close()
        }
    }

    @Test
    fun `TCP-06 closing a link twice is safe`() = runBlocking {
        val socket = FakeSocket(ScriptedInputStream(Wire.End))
        val link = TcpLink(socket)

        link.close()
        link.close()
        assertTrue(socket.isClosed)
        assertNull(withTimeout(5_000) { link.incoming.firstOrNull() })
    }

    private fun resumingReader(
        vararg wires: Wire,
        timeoutMs: AtomicInteger = AtomicInteger(0),
    ): Pair<FrameReader, ScriptedInputStream> {
        val stream = ScriptedInputStream(*wires)
        return FrameReader(DeadlineLiftedInputStream(stream) { timeoutMs.get() }) to stream
    }
}

/** Действие управляемого потока: байты, таймаут, EOF, ошибка или блокировка. */
private sealed interface Wire {
    class Deliver(val bytes: ByteArray) : Wire

    object Timeout : Wire

    object End : Wire

    class Fail(val error: Exception) : Wire

    class BlockingTimeout(val started: CountDownLatch, val release: CountDownLatch) : Wire

    class BlockingFailure(
        val started: CountDownLatch,
        val release: CountDownLatch,
        val error: Exception,
    ) : Wire
}

/**
 * Поток, который отдаёт заранее заданные действия по одному.
 *
 * [Wire.Timeout] и [Wire.BlockingTimeout] бросают [SocketTimeoutException]
 * ровно в момент чтения, поэтому тест видит реальную позицию внутри кадра.
 */
private class ScriptedInputStream(vararg wires: Wire) : InputStream() {
    private val pending = ArrayDeque(wires.toList())
    private var current = ByteArray(0)
    private var offset = 0

    @Suppress("ThrowsCount") // Scripted failures are the point of this test stream.
    private fun fill(): Boolean {
        while (offset >= current.size) {
            val wire = pending.pollFirst() ?: return false
            when (wire) {
                is Wire.Deliver -> {
                    current = wire.bytes
                    offset = 0
                }
                Wire.Timeout -> throw SocketTimeoutException("scripted timeout")
                Wire.End -> return false
                is Wire.Fail -> throw wire.error
                is Wire.BlockingTimeout -> {
                    wire.started.countDown()
                    wire.release.await()
                    throw SocketTimeoutException("scripted blocking timeout")
                }
                is Wire.BlockingFailure -> {
                    wire.started.countDown()
                    wire.release.await()
                    throw wire.error
                }
            }
        }
        return true
    }

    override fun read(): Int {
        if (!fill()) return -1
        return current[offset++].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (!fill()) return -1
        val count = minOf(length, current.size - offset)
        current.copyInto(buffer, bufferOffset, offset, offset + count)
        offset += count
        return count
    }
}

/** Сокет с управляемым потоком и наблюдаемым soTimeout. */
private class FakeSocket(private val input: InputStream) : Socket() {
    @Volatile
    var readTimeoutMs: Int = 0

    private var closed = false

    override fun getInputStream(): InputStream = input

    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()

    override fun getSoTimeout(): Int = readTimeoutMs

    override fun setSoTimeout(timeout: Int) {
        readTimeoutMs = timeout
    }

    override fun close() {
        closed = true
    }

    override fun isClosed(): Boolean = closed
}
