package dev.trainchat.net

import android.bluetooth.BluetoothSocket
import dev.trainchat.transport.FrameReader
import dev.trainchat.transport.FrameWriter
import dev.trainchat.transport.Link
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class BleLink(private val socket: BluetoothSocket) : Link {
    val peerAddress: String = socket.remoteDevice.address
    private val reader = FrameReader(socket.inputStream.buffered())
    private val writer = FrameWriter(socket.outputStream)
    private val writes = Mutex()
    private val frames = Channel<ByteArray>(4)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var deadline: Job? = null
    override val incoming = frames.receiveAsFlow()

    init {
        setReadTimeout(10_000)
        scope.launch {
            try {
                while (true) frames.send(reader.readFrame() ?: break)
            } catch (_: java.io.IOException) {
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
        withContext(Dispatchers.IO) {
            writes.withLock {
                val timeout = watchdog(15_000L)
                try {
                    writer.writeFrame(payload)
                } finally {
                    timeout.cancel()
                }
            }
        }
    }

    fun dispose() {
        runCatching { socket.close() }
        frames.close()
        scope.cancel()
    }

    override suspend fun close() = dispose()
}
