package dev.trainchat.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.connect.ConnectionFailure
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStateView
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Participant
import dev.trainchat.proto.Role
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow

/** Deterministic connection view for Compose coverage tests. */
internal class FakeConnectionStateView(
    status: ConnectionStatus = ConnectionStatus.Idle,
    failure: ConnectionFailure? = null,
    error: String? = null,
    peer: DeviceInfo? = null,
    participants: List<Participant> = emptyList(),
    override val isHost: Boolean = false,
    override val localParticipantId: String = "local",
    lastPayload: PairingPayload? = null,
) : ConnectionStateView {
    override val status = MutableStateFlow(status)
    override val failure = MutableStateFlow(failure)
    override val error = MutableStateFlow(error)
    override val lastPayload = MutableStateFlow(lastPayload)
    override val peer = MutableStateFlow(peer)
    override val participants = MutableStateFlow(participants)

    var lastReadyRequest: Boolean? = null
        private set
    var closeRoomCalls = 0
        private set
    var joinedPayload: PairingPayload? = null
        private set
    var joinedAddress: Pair<PairingPayload, String>? = null
        private set

    override fun setLocalReady(ready: Boolean) {
        lastReadyRequest = ready
    }

    override fun closeRoom() {
        closeRoomCalls++
    }

    override fun join(payload: PairingPayload) {
        joinedPayload = payload
    }

    override fun joinAt(payload: PairingPayload, address: String) {
        joinedAddress = payload to address
    }
}

internal fun initCoverageUiEnvironment() {
    InstallTokenCipher.setKeySourceForTesting {
        SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    }
    MediaLibraryStore.resetForTests()
    MovieSelectionStore.clear()
    val context = ApplicationProvider.getApplicationContext<Context>()
    context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
    SettingsStore.init(context)
    MediaLibraryStore.init(context)
}

internal fun resetCoverageUiEnvironment() {
    MediaLibraryStore.resetForTests()
    MovieSelectionStore.clear()
}

internal fun samplePeer(name: String = "Аня") = DeviceInfo(role = Role.GUEST, name = name)

internal fun sampleFailure(
    kind: ConnectionFailureKind = ConnectionFailureKind.OTHER,
    message: String = "Сбой сети",
) = ConnectionFailure(kind = kind, message = message)
