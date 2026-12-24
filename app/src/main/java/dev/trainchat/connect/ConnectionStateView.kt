package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Participant
import kotlinx.coroutines.flow.StateFlow

/**
 * Read/action surface of a connection needed by UI state holders.
 * Implemented by [ConnectionManager] in production and by
 * deterministic fakes in Compose tests.
 */
interface ConnectionStateView {
    val status: StateFlow<ConnectionStatus>
    val failure: StateFlow<ConnectionFailure?>
    val error: StateFlow<String?>
    val lastPayload: StateFlow<PairingPayload?>
    val peer: StateFlow<DeviceInfo?>
    val participants: StateFlow<List<Participant>>
    val isHost: Boolean
    val localParticipantId: String
    fun setLocalReady(ready: Boolean)
    fun closeRoom()
    fun join(payload: PairingPayload)
    fun joinAt(payload: PairingPayload, address: String)
}
