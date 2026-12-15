package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload

/** Persistence port used by connection lifecycle code. */
interface SessionHistory {
    fun saveSessionAsync(role: String, payload: PairingPayload, stage: String = "connected")
    fun clearLastSessionAsync()

    data object None : SessionHistory {
        override fun saveSessionAsync(role: String, payload: PairingPayload, stage: String) = Unit
        override fun clearLastSessionAsync() = Unit
    }
}
