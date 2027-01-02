package dev.trainchat.chat

import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession

/** Immutable snapshot for one attached session. */
internal data class TransportPeer(
    val session: MessageSession,
    val info: DeviceInfo,
    val ready: Boolean = false,
    val writer: PeerFrameWriter = PeerFrameWriter(),
)

/** Serializes membership and publishes immutable snapshots to concurrent peer actors. */
internal class ParticipantRoster {
    private var peers: List<TransportPeer> = emptyList()

    @Synchronized
    fun snapshot(): List<TransportPeer> = peers

    @Synchronized
    fun add(peer: TransportPeer) {
        peers = peers + peer
    }

    @Synchronized
    fun update(session: MessageSession, transform: (TransportPeer) -> TransportPeer): Boolean {
        val index = peers.indexOfFirst { it.session === session }
        if (index < 0) return false
        peers = peers.toMutableList().also { it[index] = transform(it[index]) }.toList()
        return true
    }

    @Synchronized
    fun remove(session: MessageSession): List<TransportPeer> {
        val removed = peers.filter { it.session === session }
        removed.forEach { it.writer.close() }
        if (removed.isNotEmpty()) peers = peers.filterNot { it.session === session }
        return removed
    }

    @Synchronized
    fun clear(): List<TransportPeer> = peers.also { removed ->
        removed.forEach { it.writer.close() }
        peers = emptyList()
    }
}
