package dev.trainchat.chat

import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * One FIFO writer per peer, before signing/serialization and nonce allocation.
 *
 * A second gate admits only one photo chunk to the writer at a time. Even
 * multiple concurrent photos cannot put a train of chunks ahead of controls.
 * The FIFO writer also gives a waiting photo a turn under sustained traffic.
 * Ordinary frames retain their relative order; photo headers are ordinary
 * frames and each producer awaits its previous write before sending a chunk.
 *
 * Admission backpressures callers rather than allocating another frame buffer.
 */
internal class PeerFrameWriter {
    private val writer = Mutex()
    private val bulkAdmission = Mutex()
    private val ordinaryAdmission = Semaphore(16)

    @Volatile
    private var closed = false

    suspend fun <T> write(bulk: Boolean, block: suspend () -> T): T = if (bulk) {
        bulkAdmission.withLock { writeFrame(block) }
    } else {
        ordinaryAdmission.withPermit { writeFrame(block) }
    }

    private suspend fun <T> writeFrame(block: suspend () -> T): T = writer.withLock {
        if (closed) throw IOException("Peer writer closed")
        block()
    }

    fun close() {
        closed = true
    }
}
