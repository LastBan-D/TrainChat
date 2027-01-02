package dev.trainchat.chat

import dev.trainchat.diag.TransferProbe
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

    suspend fun <T> write(bulk: Boolean, block: suspend () -> T): T {
        val queued = TransferProbe.begin()
        return if (bulk) {
            bulkAdmission.withLock { writeFrame(queued, block) }
        } else {
            ordinaryAdmission.withPermit { writeFrame(queued, block) }
        }
    }

    /** Keep bulk admission until the peer has drained this chunk, not the writer mutex. */
    suspend fun <T> writePacedBulk(block: suspend () -> T, awaitReceipt: suspend (T) -> Unit) {
        val queued = TransferProbe.begin()
        bulkAdmission.withLock {
            val receipt = writeFrame(queued, block)
            awaitReceipt(receipt)
        }
    }

    private suspend fun <T> writeFrame(queued: Long?, block: suspend () -> T): T = writer.withLock {
        if (closed) throw IOException("Peer writer closed")
        TransferProbe.end(TransferProbe.Phase.PEER_QUEUE, 0, queued)
        block()
    }

    fun close() {
        closed = true
    }
}
