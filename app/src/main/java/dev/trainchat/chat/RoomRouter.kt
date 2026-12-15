package dev.trainchat.chat

/** Selects recipients from one immutable room snapshot for broadcast or relay. */
internal class RoomRouter {
    fun broadcast(peers: List<TransportPeer>): List<TransportPeer> = peers

    fun relay(peers: List<TransportPeer>, origin: TransportPeer): List<TransportPeer> = peers.filter { it.session !== origin.session }
}
