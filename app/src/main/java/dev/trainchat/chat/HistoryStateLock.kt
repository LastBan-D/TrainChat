package dev.trainchat.chat

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Writers (including room transitions and activation) reserve publication order
 * before taking the state lock. Only in-memory snapshots may bypass that queue.
 * A snapshot must never wait for storage or for a writer.
 */
internal class HistoryStateLock {
    private val writers = Mutex()
    private val state = Mutex()

    suspend inline fun <T> withLock(block: () -> T): T = writers.withLock {
        state.withLock { block() }
    }

    suspend fun <T> snapshot(block: () -> T): T = state.withLock { block() }

    /** Called inside withLock. Keep the writer reservation across durable I/O. */
    suspend fun <T> duringStorage(block: suspend () -> T): T {
        state.unlock()
        try {
            return block()
        } finally {
            // The outer withLock must own state again even on cancellation.
            withContext(NonCancellable) { state.lock() }
        }
    }
}
