package dev.trainchat.chat

import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Participant
import dev.trainchat.proto.Role
import dev.trainchat.proto.RoomParticipants
import dev.trainchat.proto.Welcome
import dev.trainchat.transport.FakeLinkPair
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверяет получение последнего состава после поздней подписки транспорта. */
class SwitchableTransportRosterTest {

    @Test
    fun `late attach misses first roster but recovers via replay`() = runBlocking {
        val pair = FakeLinkPair.create()
        val hostSession = MessageSession(
            channel = pair.a,
            local = DeviceInfo(role = Role.HOST, name = "Host", id = "host-id"),
            scope = this,
        )
        val guestSession = MessageSession(
            channel = pair.b,
            local = DeviceInfo(role = Role.GUEST, name = "Guest", id = "guest-id"),
            scope = this,
        )
        val guestTransport = SwitchableTransport(this)
        try {
            hostSession.start()
            guestSession.start()
            withTimeout(10_000) {
                hostSession.state.first { it == MessageSessionState.Ready }
                guestSession.state.first { it == MessageSessionState.Ready }
            }

            hostSession.send(Welcome(deviceName = "Host"))
            val roster = listOf(
                Participant(id = "host-id", name = "Host", isHost = true),
                Participant(id = "guest-id", name = "Guest", isHost = false),
            )
            hostSession.send(RoomParticipants(roster))
            hostSession.send(MediaUpdate(media = MediaInfo(name = "roster-barrier")))
            withTimeout(10_000) {
                guestSession.peer.first { it?.media?.name == "roster-barrier" }
            }

            // Поздняя подписка: `messages` уже потерял кадр, но roster с replay=1
            // должен отдать последний состав сразу после attach().
            guestTransport.configureLocal("guest-id", "Guest")
            guestTransport.attach(guestSession)
            val received = withTimeout(10_000) {
                guestTransport.participants.first { it.isNotEmpty() }
            }
            assertEquals(
                "состав после поздней подписки",
                listOf("host-id", "guest-id"),
                received.map { it.id },
            )
            assertTrue(
                "хост помечен хостом",
                received.first { it.id == "host-id" }.isHost,
            )
        } finally {
            guestTransport.detach()
            hostSession.close()
            guestSession.close()
        }
    }

    @Test
    fun `roster before welcome is buffered and picked up by guest transport`() = runBlocking {
        val pair = FakeLinkPair.create()
        val hostSession = MessageSession(
            channel = pair.a,
            local = DeviceInfo(role = Role.HOST, name = "Host", id = "host-id"),
            scope = this,
        )
        val guestSession = MessageSession(
            channel = pair.b,
            local = DeviceInfo(role = Role.GUEST, name = "Guest", id = "guest-id"),
            scope = this,
        )
        val guestTransport = SwitchableTransport(this)
        try {
            hostSession.start()
            guestSession.start()
            withTimeout(10_000) {
                hostSession.state.first { it == MessageSessionState.Ready }
                guestSession.state.first { it == MessageSessionState.Ready }
            }
            val roster = listOf(
                Participant(id = "host-id", name = "Host", isHost = true),
                Participant(id = "guest-id", name = "Guest", isHost = false),
            )
            hostSession.send(RoomParticipants(roster))
            hostSession.send(Welcome(deviceName = "Host"))
            hostSession.send(MediaUpdate(media = MediaInfo(name = "roster-barrier")))
            withTimeout(10_000) {
                guestSession.peer.first { it?.media?.name == "roster-barrier" }
            }

            guestTransport.configureLocal("guest-id", "Guest")
            guestTransport.attach(guestSession)
            val received = withTimeout(10_000) {
                guestTransport.participants.first { it.isNotEmpty() }
            }
            assertEquals(listOf("host-id", "guest-id"), received.map { it.id })
        } finally {
            guestTransport.detach()
            hostSession.close()
            guestSession.close()
        }
    }
}
