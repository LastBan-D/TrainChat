package dev.trainchat.bt

import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Реальный канал поверх Bluetooth Classic RFCOMM. */
class RfcommLink(private val socket: BluetoothSocket) : Link {

    private val reader = FrameReader(socket.inputStream)
    private val writer = FrameWriter(socket.outputStream)
    private val writeMutex = Mutex()

    override val incoming: Flow<ByteArray> = flow {
        while (true) {
            val frame = reader.readFrame() ?: break
            emit(frame)
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun send(payload: ByteArray) {
        writeMutex.withLock {
            writer.writeFrame(payload)
        }
    }

    override suspend fun close() {
        runCatching { socket.close() }
    }
}
