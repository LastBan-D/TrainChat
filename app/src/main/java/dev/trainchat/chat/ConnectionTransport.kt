package dev.trainchat.chat

import dev.trainchat.proto.CloseReason
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.Message
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.Participant
import dev.trainchat.proto.SystemEventKind
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Connection-facing operations implemented by the room transport adapter. */
@Suppress("TooManyFunctions") // The adapter spans the lifecycle of the same room transport.
interface ConnectionTransport {
    val participants: StateFlow<List<Participant>>
    val anchorRequests: Flow<Unit>

    suspend fun send(message: Message)
    fun setLocalReady(ready: Boolean)
    fun closeAll()
    fun detach()
    fun detach(session: MessageSession)
    fun tryAttachHostPeer(newSession: MessageSession, announce: Boolean): CloseReason?
    fun publishParticipants()
    fun broadcastSystem(kind: SystemEventKind, actorName: String?)
    fun remove(session: MessageSession): Boolean
    fun peerInfo(peerId: String): DeviceInfo?
    fun mediaForPeer(peerId: String): MediaInfo?
    fun attach(newSession: MessageSession)
}
