package dev.trainchat.chat

import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serialize operations on the same message/session only. Entries exist only
 * while an operation owns or awaits the lock; no unbounded history of IDs.
 */
internal class ActiveMessageLocks<K> {
    private class Entry(val mutex: Mutex = Mutex(), var users: Int = 0)

    private val entries = mutableMapOf<K, Entry>()

    @Synchronized
    private fun acquire(key: K): Entry = entries.getOrPut(key) { Entry() }.also { it.users++ }

    @Synchronized
    private fun release(key: K, entry: Entry) {
        entry.users--
        if (entry.users == 0) entries.remove(key)
    }

    suspend fun <T> withLock(key: K, block: suspend () -> T): T {
        val entry = acquire(key)
        try {
            return entry.mutex.withLock { block() }
        } finally {
            release(key, entry)
        }
    }

    @Synchronized
    @VisibleForTesting
    internal fun activeCount(): Int = entries.size
}
