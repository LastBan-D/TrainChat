package dev.trainchat.net

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Владение сокетами при отмене: ресурс, созданный внутри withContext, не
 * должен теряться, если корутина отменена при возврате значения вызывающему.
 */
class TcpOwnershipTest {

    @Test
    fun `NET-01 cancelling connect before handoff closes every socket`() = runBlocking {
        repeat(3) { attempt ->
            val socket = ControlledSocket(blockConnect = true)
            val job = launch(Dispatchers.IO) {
                runCatching { TcpClient.connectWith("127.0.0.1", 9, socketFactory = { socket }) }
            }
            assertTrue("connect did not start on attempt $attempt", socket.connectStarted.await(5, TimeUnit.SECONDS))
            job.cancel()
            socket.connectRelease.countDown()
            job.join()

            assertTrue("socket leaked on attempt $attempt", socket.closed.get())
        }
    }

    @Test
    fun `NET-02 a registered resource is closed when the handoff is cancelled`() = runBlocking {
        val resource = FakeCloseable()
        val registered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            runCatching {
                withOwnedHandoff<FakeCloseable, FakeCloseable> { register ->
                    withContext(Dispatchers.IO) {
                        register(resource)
                        registered.countDown()
                        release.await()
                        resource
                    }
                }
            }
        }

        assertTrue(registered.await(5, TimeUnit.SECONDS))
        job.cancel()
        release.countDown()
        job.join()

        assertTrue("resource leaked after a cancelled handoff", resource.closed.get())
    }

    @Test
    fun `NET-02 a completed handoff keeps the resource owned by the caller`() = runBlocking {
        val value = withOwnedHandoff<FakeCloseable, FakeCloseable> { register ->
            withContext(Dispatchers.IO) {
                FakeCloseable().also(register)
            }
        }

        assertTrue(!value.closed.get())
        value.close()
    }

    @Test
    fun `NET-05 a link creation failure closes the socket`() = runBlocking {
        val socket = ControlledSocket(failStreams = true)

        val error = runCatching {
            TcpClient.connectWith("127.0.0.1", 9, socketFactory = { socket })
        }.exceptionOrNull()

        assertTrue("expected an IO failure, got $error", error is IOException)
        assertTrue("socket leaked after a failed link creation", socket.closed.get())
    }

    @Test
    fun `NET-06 closing the server twice is safe`() = runBlocking {
        val server = TcpServer(0, bindAddress = "127.0.0.1")
        server.start()

        server.close()
        server.close()
        assertTrue(runCatching { server.accept() }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun `NET-08 closing the server unblocks accept`() = runBlocking {
        val server = TcpServer(0, bindAddress = "127.0.0.1")
        server.start()
        val accepting = async(Dispatchers.IO) { runCatching { server.accept() } }

        server.close()

        val result = withTimeout(5_000) { accepting.await() }
        assertTrue("accept must fail after close, got $result", result.isFailure)
    }

    private class FakeCloseable : AutoCloseable {
        val closed = AtomicBoolean(false)

        override fun close() {
            closed.set(true)
        }
    }

    /**
     * Сокет с управляемым connect и потоками. Позволяет детерминированно
     * попасть в окно отмены между созданием ресурса и передачей владельцу.
     */
    private class ControlledSocket(
        private val blockConnect: Boolean = false,
        private val failStreams: Boolean = false,
    ) : Socket() {
        val closed = AtomicBoolean(false)
        val connectStarted = CountDownLatch(1)
        val connectRelease = CountDownLatch(1)

        override fun connect(endpoint: SocketAddress, timeout: Int) {
            if (!blockConnect) return
            connectStarted.countDown()
            connectRelease.await(10, TimeUnit.SECONDS)
        }

        override fun getInputStream(): InputStream {
            if (failStreams) throw IOException("stream unavailable")
            return ByteArrayInputStream(ByteArray(0))
        }

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun close() {
            closed.set(true)
        }

        override fun isClosed(): Boolean = closed.get()
    }
}
