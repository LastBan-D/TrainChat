package dev.trainchat.proto

import dev.trainchat.crypto.MessageSigner
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.transport.FakeLinkPair
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageSessionBranchesTest {

    private fun TestScope.scriptedSession(
        channel: ScriptedFrameChannel,
        role: Role = Role.GUEST,
        pinnedPeerSigningKey: String? = null,
    ): MessageSession = MessageSession(
        channel = channel,
        local = DeviceInfo(role, "Local"),
        scope = backgroundScope,
        workDispatcher = UnconfinedTestDispatcher(testScheduler),
        pinnedPeerSigningKey = pinnedPeerSigningKey,
    )

    private fun validHello(role: Role = Role.HOST): Hello {
        val identity = SoftwareDeviceIdentity
        val deviceId = "remote-device-1"
        return Hello(
            role = role,
            deviceName = "Remote Phone",
            deviceId = deviceId,
            signingKey = identity.publicKeyBase64(),
            keyProofV2 = identity.sign(
                MessageSigner.helloPayloadV2(
                    roomId = "",
                    deviceId = deviceId,
                    authToken = "",
                    role = role.name,
                ),
            ),
        )
    }

    private class ScriptedFrameChannel : dev.trainchat.transport.FrameChannel {
        val incomingFrames = MutableSharedFlow<ByteArray>(extraBufferCapacity = 16)
        val sentFrames = mutableListOf<ByteArray>()
        override val incoming = incomingFrames
        override suspend fun send(payload: ByteArray) {
            sentFrames += payload
        }

        suspend fun emit(vararg messages: Message) {
            messages.forEach { incomingFrames.emit(MessageCodec.encode(it)) }
        }
    }

    @Test
    fun `corrupt frame before hello fails handshake`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        session.start()
        runCurrent()
        pair.b.send(byteArrayOf(1, 2, 3, 4))
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
        assertEquals("invalid message format", session.failureReason)
    }

    @Test
    fun `corrupt frame in established session is ignored`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)

        pair.b.send(byteArrayOf(9, 8, 7))
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)
        assertNull(host.failureReason)
    }

    @Test
    fun `replayed hello after ready fails the session`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        host.start()
        guest.start()
        runCurrent()

        pair.b.send(MessageCodec.encode(validHello().copy(role = Role.GUEST)))
        runCurrent()
        assertEquals("replayed hello", host.failureReason)
        assertEquals(MessageSessionState.Failed, host.state.value)
    }

    @Test
    fun `host ignores welcome and room participants`() = runTest {
        val channel = ScriptedFrameChannel()
        val session = scriptedSession(channel, role = Role.HOST)
        session.start()
        runCurrent()
        channel.emit(validHello(role = Role.GUEST))
        runCurrent()
        assertEquals(MessageSessionState.Ready, session.state.value)

        val rosters = mutableListOf<RoomParticipants>()
        backgroundScope.launch { session.roster.collect { rosters += it } }
        channel.emit(Welcome(deviceName = "Guest Phone"), RoomParticipants(emptyList()))
        runCurrent()
        assertFalse(session.welcomeReceived.value)
        assertTrue(rosters.isEmpty())
    }

    @Test
    fun `guest applies welcome and buffered participants arriving before hello`() = runTest {
        val channel = ScriptedFrameChannel()
        val session = scriptedSession(channel, role = Role.GUEST)
        session.start()
        val roster = mutableListOf<RoomParticipants>()
        backgroundScope.launch { session.roster.collect { roster += it } }
        runCurrent()

        channel.emit(
            Welcome(deviceName = "Host Updated"),
            RoomParticipants(listOf(Participant("host-device-1", "Host Updated", isHost = true, ready = true))),
            validHello(),
        )
        runCurrent()

        assertEquals(MessageSessionState.Ready, session.state.value)
        assertTrue(session.welcomeReceived.value)
        assertEquals("Host Updated", session.peer.value?.name)
        assertEquals(1, roster.size)
        assertEquals("host-device-1", roster.single().participants.single().id)
    }

    @Test
    fun `bye with and without reason closes the session`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        host.start()
        guest.start()
        runCurrent()

        pair.b.send(MessageCodec.encode(Bye(CloseReason.JoinRejected)))
        runCurrent()
        assertEquals(MessageSessionState.Closed, host.state.value)
        assertEquals(CloseReason.JoinRejected, host.peerClosed.value)

        val otherChannel = ScriptedFrameChannel()
        val other = MessageSession(
            channel = otherChannel,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        other.start()
        runCurrent()
        otherChannel.emit(Bye())
        runCurrent()
        assertEquals(MessageSessionState.Closed, other.state.value)
        assertEquals(CloseReason.Closed, other.peerClosed.value)
    }

    @Test
    fun `pinned signing key mismatch rejects hello`() = runTest {
        val channel = ScriptedFrameChannel()
        val session = scriptedSession(channel, pinnedPeerSigningKey = "pinned-different-key")
        session.start()
        runCurrent()
        channel.emit(validHello())
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
        assertEquals("host key mismatch", session.failureReason)
    }

    @Test
    fun `hello without signing key fails identity validation`() = runTest {
        val channel = ScriptedFrameChannel()
        val session = scriptedSession(channel)
        session.start()
        runCurrent()
        channel.emit(validHello().copy(signingKey = "", keyProofV2 = ""))
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
        assertEquals("identity", session.failureReason)
    }

    @Test
    fun `welcome media metadata is bounded to wire limits`() = runTest {
        val channel = ScriptedFrameChannel()
        val session = scriptedSession(channel)
        session.start()
        runCurrent()
        channel.emit(validHello())
        runCurrent()

        channel.emit(
            Welcome(
                deviceName = "Host",
                media = MediaInfo(name = "n".repeat(300), sha256 = "h".repeat(300)),
            ),
        )
        runCurrent()
        assertEquals(160, session.peer.value?.media?.name?.length)
        assertEquals(128, session.peer.value?.media?.sha256?.length)
    }

    @Test
    fun `updatePeerMedia replaces peer media after ready`() = runTest {
        val channel = ScriptedFrameChannel()
        val session = scriptedSession(channel)
        session.start()
        runCurrent()
        channel.emit(validHello())
        runCurrent()

        session.updatePeerMedia(MediaInfo(name = "movie.mp4"))
        assertEquals("movie.mp4", session.peer.value?.media?.name)
        session.updatePeerMedia(null)
        assertNull(session.peer.value?.media)
    }
}
