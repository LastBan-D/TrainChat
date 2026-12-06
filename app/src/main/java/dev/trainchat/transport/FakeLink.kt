package dev.trainchat.transport

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Два связанных канала в памяти — «два телефона» в одном процессе.
 *
 * Позволяет прогонять протокол (чат, синхронизацию, передачу файлов) в обычных
 * JVM-тестах, без Bluetooth, эмулятора и устройств.
 */
class FakeLinkPair private constructor(
    private val left: FakeLink,
    private val right: FakeLink,
) {
    val a: Link get() = left
    val b: Link get() = right

    /** Имитация потери связи: оба потока завершаются. */
    fun simulateDisconnect() {
        left.closeNow()
        right.closeNow()
    }

    companion object {
        /** @param latencyMillis искусственная задержка доставки каждого кадра. */
        fun create(latencyMillis: Long = 0): FakeLinkPair {
            val toA = Channel<ByteArray>(Channel.UNLIMITED)
            val toB = Channel<ByteArray>(Channel.UNLIMITED)
            return FakeLinkPair(
                left = FakeLink(incomingChannel = toA, outgoingChannel = toB, latencyMillis = latencyMillis),
                right = FakeLink(incomingChannel = toB, outgoingChannel = toA, latencyMillis = latencyMillis),
            )
        }
    }
}

class FakeLink(
    private val incomingChannel: Channel<ByteArray>,
    private val outgoingChannel: Channel<ByteArray>,
    private val latencyMillis: Long,
) : Link {

    private val writeMutex = Mutex()

    @Volatile
    private var closed = false

    override val incoming: Flow<ByteArray> = incomingChannel.receiveAsFlow()

    override suspend fun send(payload: ByteArray) {
        writeMutex.withLock {
            check(!closed) { "link is closed" }
            if (latencyMillis > 0) delay(latencyMillis)
            outgoingChannel.send(payload)
        }
    }

    override suspend fun close() {
        closeNow()
    }

    fun closeNow() {
        closed = true
        incomingChannel.close()
    }
}
