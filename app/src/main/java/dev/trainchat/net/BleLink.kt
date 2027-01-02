package dev.trainchat.net

import dev.trainchat.diag.TransferProbe
import dev.trainchat.transport.FrameReader
import dev.trainchat.transport.FrameWriter
import dev.trainchat.transport.Link
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class BleLink(
    val peerAddress: String,
    input: InputStream,
    output: OutputStream,
    private val closeSocket: () -> Unit,
) : Link {
    private val closed = AtomicBoolean()
    private val reader = FrameReader(input.buffered())
    private val writer = FrameWriter(output)
    private val writes = Mutex()
    private val frames = Channel<ByteArray>(4)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var deadline: Job? = null
    override val incoming = frames.receiveAsFlow()

    init {
        setReadTimeout(10_000)
        scope.launch {
            try {
                while (true) {
                    val started = TransferProbe.begin()
                    val onHeader: ((Int) -> Unit)? = if (started == null) {
                        null
                    } else {
                        { size -> TransferProbe.end(TransferProbe.Phase.FRAME_HEADER, size, started) }
                    }
                    val frame = reader.readFrame(onHeader) ?: break
                    TransferProbe.end(TransferProbe.Phase.SOCKET_READ, frame.size, started)
                    frames.send(frame)
                }
            } catch (_: IOException) {
                // Peer disconnected.
            } finally {
                dispose()
            }
        }
    }

    @Synchronized
    fun setReadTimeout(timeoutMs: Int) {
        deadline?.cancel()
        deadline = if (timeoutMs > 0) watchdog(timeoutMs.toLong()) else null
    }

    private fun watchdog(ms: Long) = scope.launch {
        delay(ms)
        dispose()
    }

    override suspend fun send(payload: ByteArray) {
        val queued = TransferProbe.begin()
        withContext(Dispatchers.IO) {
            writes.withLock {
                if (closed.get()) throw IOException("BLE link closed")
                TransferProbe.end(TransferProbe.Phase.SOCKET_QUEUE, payload.size, queued)
                val timeout = watchdog(15_000L)
                val started = TransferProbe.begin()
                try {
                    writer.writeFrame(payload)
                    TransferProbe.end(TransferProbe.Phase.SOCKET_WRITE, payload.size, started)
                } catch (failure: IOException) {
                    // A partial frame cannot be followed by another length prefix.
                    dispose()
                    throw failure
                } finally {
                    timeout.cancel()
                }
            }
        }
    }

    fun dispose() {
        if (!closed.compareAndSet(false, true)) return
        scope.cancel()
        runCatching { closeSocket() }
        frames.close()
    }

    override suspend fun close() = withContext(NonCancellable + Dispatchers.IO) { dispose() }
}
