package dev.trainchat.net

import dev.trainchat.transport.FrameReader
import dev.trainchat.transport.FrameWriter
import dev.trainchat.transport.Link
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Socket

/** Канал поверх TCP-сокета. Формат кадров тот же, что был в Bluetooth-версии. */
class TcpLink(private val socket: Socket) : Link {

    private val reader = FrameReader(socket.getInputStream())
    private val writer = FrameWriter(socket.getOutputStream())
    private val writeMutex = Mutex()

    override val incoming: Flow<ByteArray> = flow {
        while (true) {
            val frame = reader.readFrame() ?: break
            emit(frame)
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun send(payload: ByteArray) {
        writeMutex.withLock { writer.writeFrame(payload) }
    }

    override suspend fun close() {
        runCatching { socket.close() }
    }
}
