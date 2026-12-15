package dev.trainchat.connect

import dev.trainchat.data.SettingsStore
import dev.trainchat.proto.Role
import java.util.Base64

/** Keeps host installation secrets out of Hello and scopes guest tokens to a room PSK. */
internal class ConnectionAuthTokens(authToken: String) {
    private val explicitToken = authToken.takeIf { it.isNotBlank() }
    private val installToken = explicitToken ?: SettingsStore.installToken()

    fun forHello(role: Role, psk: ByteArray): String {
        if (role == Role.HOST) return ""
        explicitToken?.let { return it }
        val roomKey = Base64.getEncoder().encodeToString(psk)
        return SettingsStore.hostScopedToken(installToken, roomKey)
    }
}
