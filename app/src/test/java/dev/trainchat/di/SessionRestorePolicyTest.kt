package dev.trainchat.di

import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.LastSession
import java.util.Base64
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRestorePolicyTest {

    @Test
    fun `notification waits for history during each active guest connection stage`() {
        val stages = listOf(
            ConnectionStatus.Searching,
            ConnectionStatus.Connecting,
            ConnectionStatus.Handshaking,
            ConnectionStatus.WaitingApproval,
            ConnectionStatus.Connected,
            ConnectionStatus.Reconnecting,
        )
        for (stage in stages) {
            assertEquals(OpenChatAction.WAIT_FOR_ROUTE, decideOpenChat(true, false, false, stage))
        }
        for (terminal in listOf(ConnectionStatus.RoomClosed, ConnectionStatus.Failed)) {
            assertEquals(OpenChatAction.GO_HOME, decideOpenChat(true, false, true, terminal))
        }
    }

    @Test
    fun `old last session json without stage decodes with default stage`() {
        val json = Json { ignoreUnknownKeys = true }
        val decoded = json.decodeFromString<LastSession>(
            """{"role":"guest","payload":"$payload","savedAt":123}""",
        )

        assertEquals("guest", decoded.role)
        assertEquals("connected", decoded.stage)
        assertEquals(123L, decoded.savedAt)
    }

    @Test
    fun `last session stage round trips`() {
        val json = Json { ignoreUnknownKeys = true }
        val saved = LastSession(
            role = "host",
            payload = payload,
            savedAt = 123L,
            stage = "hosting",
        )

        val decoded = json.decodeFromString<LastSession>(json.encodeToString(LastSession.serializer(), saved))

        assertEquals(saved, decoded)
        assertEquals("hosting", decoded.stage)
    }

    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
    private val payload = PairingPayload(
        port = 47600,
        pskBase64 = psk,
        displayName = "Room",
        hostAddress = "192.168.1.10",
    ).encode()

    private fun session(savedAt: Long = 10_000L, rawPayload: String = payload) = LastSession(
        role = "guest",
        payload = rawPayload,
        savedAt = savedAt,
    )

    @Test
    fun `saved session is usable inside the ttl window`() {
        assertTrue(isSavedSessionUsable(session(), now = 10_000L))
        assertTrue(isSavedSessionUsable(session(), now = 10_000L + SAVED_SESSION_TTL_MS - 1))
    }

    @Test
    fun `saved session expires after ttl and rejects invalid payloads`() {
        assertFalse(isSavedSessionUsable(session(), now = 10_000L + SAVED_SESSION_TTL_MS))
        assertFalse(isSavedSessionUsable(session(savedAt = 0L), now = 10_000L))
        assertFalse(isSavedSessionUsable(session(rawPayload = "not-a-payload"), now = 10_000L))
        assertFalse(isSavedSessionUsable(null, now = 10_000L))
        assertFalse(isSavedSessionUsable(session(savedAt = 20_000L), now = 10_000L))
    }

    @Test
    fun `protected route without saved session goes home only after history is loaded`() {
        assertEquals(
            InitialRouteAction.WAIT,
            decideInitialRoute(
                historyLoaded = false,
                currentRoute = "chat",
                status = ConnectionStatus.Idle,
                hasSavedSession = false,
            ),
        )
        assertEquals(
            InitialRouteAction.GO_HOME,
            decideInitialRoute(
                historyLoaded = true,
                currentRoute = "chat",
                status = ConnectionStatus.Idle,
                hasSavedSession = false,
            ),
        )
    }

    @Test
    fun `protected route with saved session restores once`() {
        for (route in listOf("chat", "watch", "join", "create")) {
            assertEquals(
                route,
                InitialRouteAction.RESTORE_SESSION,
                decideInitialRoute(
                    historyLoaded = true,
                    currentRoute = route,
                    status = ConnectionStatus.Idle,
                    hasSavedSession = true,
                ),
            )
        }
    }

    @Test
    fun `home and active sessions stay on their route`() {
        assertEquals(
            InitialRouteAction.STAY,
            decideInitialRoute(true, "home", ConnectionStatus.Idle, hasSavedSession = true),
        )
        assertEquals(
            InitialRouteAction.STAY,
            decideInitialRoute(true, "chat", ConnectionStatus.Connected, hasSavedSession = false),
        )
        assertEquals(InitialRouteAction.WAIT, decideInitialRoute(true, null, ConnectionStatus.Idle, false))
    }

    @Test
    fun `open chat from notification opens only a ready chat or restores saved session`() {
        assertEquals(
            OpenChatAction.WAIT_FOR_ROUTE,
            decideOpenChat(true, chatReady = false, hasSavedSession = true, status = ConnectionStatus.Connecting),
        )
        assertEquals(
            OpenChatAction.OPEN_CHAT,
            decideOpenChat(true, chatReady = true, hasSavedSession = false, status = ConnectionStatus.Connected),
        )
        assertEquals(
            OpenChatAction.RESTORE_AND_OPEN,
            decideOpenChat(true, chatReady = false, hasSavedSession = true, status = ConnectionStatus.Idle),
        )
        assertEquals(
            OpenChatAction.GO_HOME,
            decideOpenChat(true, chatReady = false, hasSavedSession = false, status = ConnectionStatus.Idle),
        )
        assertEquals(
            OpenChatAction.WAIT_FOR_ROUTE,
            decideOpenChat(false, chatReady = false, hasSavedSession = true, status = ConnectionStatus.Idle),
        )
    }
}
