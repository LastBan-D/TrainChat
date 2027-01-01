package dev.trainchat.net

import dev.trainchat.transport.FrameCodec
import dev.trainchat.transport.FrameReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BleLinkTest {
    private class Fixture {
        val input = PipedInputStream()
        val remote = PipedOutputStream(input)
        val output = ByteArrayOutputStream()
        val closes = AtomicInteger()
        val link = BleLink("peer", input, output) {
            closes.incrementAndGet()
            input.close()
            remote.close()
        }
    }

    @Test
    fun fragmentedPhotoFollowedByCommandSurvivesSubscriberHandoff() = runBlocking {
        val fixture = Fixture()
        val photo = ByteArray(40_000) { it.toByte() }
        val command = byteArrayOf(1, 2, 3)
        try {
            fixture.link.setReadTimeout(0)
            val writer = launch(Dispatchers.IO) {
                fixture.remote.write(FrameCodec.encode(photo))
                fixture.remote.write(FrameCodec.encode(command))
            }
            withTimeout(5_000L) {
                assertArrayEquals(photo, fixture.link.incoming.first())
                assertArrayEquals(command, fixture.link.incoming.first())
            }
            writer.join()
        } finally {
            fixture.link.close()
        }
    }

    @Test
    fun writesAreFramedAndClosingTwiceReleasesSocketOnce() = runBlocking {
        val fixture = Fixture()
        val frame = byteArrayOf(1, 2, 3)
        fixture.link.send(frame)
        assertArrayEquals(frame, FrameReader(fixture.output.toByteArray().inputStream()).readFrame())
        fixture.link.close()
        fixture.link.close()
        assertEquals(1, fixture.closes.get())
        assertTrue(runCatching { fixture.link.send(frame) }.exceptionOrNull() is IOException)
    }

    @Test
    fun failedFrameWriteClosesChannelBeforeAnotherSend() = runBlocking {
        val input = PipedInputStream()
        val remote = PipedOutputStream(input)
        val output = object : OutputStream() {
            var bytes = 0

            override fun write(value: Int) {
                if (++bytes == 3) throw IOException("peer lost after header")
            }
        }
        val link = BleLink("peer", input, output, remote::close)
        try {
            repeat(2) {
                assertTrue(runCatching { link.send(byteArrayOf(1)) }.exceptionOrNull() is IOException)
            }
            assertEquals(3, output.bytes)
            assertNull(withTimeout(3_000L) { link.incoming.firstOrNull() })
        } finally {
            link.close()
        }
    }

    @Test
    fun silentPeerReleasesReaderAtHandshakeDeadline() = runBlocking {
        val fixture = Fixture()
        fixture.link.setReadTimeout(50)
        assertNull(withTimeout(3_000L) { fixture.link.incoming.firstOrNull() })
        assertEquals(1, fixture.closes.get())
    }
}
