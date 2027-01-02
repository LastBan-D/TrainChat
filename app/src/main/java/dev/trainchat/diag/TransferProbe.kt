package dev.trainchat.diag

import androidx.annotation.VisibleForTesting

/**
 * Opt-in instrumentation hook. No timestamps, allocations or log writes when
 * not installed; only fixed phase names, byte counts and elapsed durations.
 */
internal object TransferProbe {
    enum class Phase {
        PEER_QUEUE,
        ENCODE,
        SEAL,
        SOCKET_QUEUE,
        SOCKET_WRITE,
        FRAME_HEADER,
        SOCKET_READ,
        OPEN,
        DECODE,
        BULK_RECEIPT,
        SIGN,
        HISTORY_COMMIT,
    }

    @Volatile
    @VisibleForTesting
    var sink: ((Phase, Int, Long) -> Unit)? = null

    fun begin(): Long? = if (sink != null) System.nanoTime() else null

    fun end(phase: Phase, bytes: Int, started: Long?) {
        if (started != null) {
            // Diagnostics must not change the result of a network operation.
            runCatching { sink?.invoke(phase, bytes, System.nanoTime() - started) }
        }
    }
}
