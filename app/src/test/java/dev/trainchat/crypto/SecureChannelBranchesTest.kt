package dev.trainchat.crypto

import dev.trainchat.proto.Role
import dev.trainchat.transport.FakeLinkPair
import dev.trainchat.transport.FrameChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SecureChannelBranchesTest {

    private val psk = ByteArray(32) { it.toByte() }
    private val otherPsk = ByteArray(32) { (it + 1).toByte() }

    private fun scriptedChannel(
        frames: Flow<ByteArray>,
        onSend: suspend (ByteArray) -> Unit = {},
    ): FrameChannel = object : FrameChannel {
        override val incoming: Flow<ByteArray> = frames
        override suspend fun send(payload: ByteArray) = onSend(payload)
    }

    @Test
    fun `channel binding is empty before handshake and after close`() = runTest {
        val pair = FakeLinkPair.create()
        val guest = SecureChannel(
            pair.b,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        assertEquals(0, guest.channelBinding().size)
        guest.close()
        assertEquals(0, guest.channelBinding().size)
    }

    @Test
    fun `handshake after close fails immediately`() = runTest {
        val pair = FakeLinkPair.create()
        val guest = SecureChannel(
            pair.b,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        guest.close()
        val error = runCatching { guest.handshake() }.exceptionOrNull()
        assertTrue(error is java.io.IOException)
    }

    @Test
    fun `guest rejects a host frame of the wrong kind`() = runTest {
        val keyPair = CryptoPrimitives.generateEphemeralKeyPair()
        val public = CryptoPrimitives.encodePublicPoint(keyPair.public as java.security.interfaces.ECPublicKey)
        val unexpected = scriptedChannel(flowOf(Handshake.init(public, psk)))
        val guest = SecureChannel(
            unexpected,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val error = runCatching { guest.handshake() }.exceptionOrNull()
        assertTrue(error is SecureChannelException)
        assertEquals(SecureChannelState.Failed, guest.state.value)
    }

    @Test
    fun `guest rejects a response with an invalid tag`() = runTest {
        val keyPair = CryptoPrimitives.generateEphemeralKeyPair()
        val public = CryptoPrimitives.encodePublicPoint(keyPair.public as java.security.interfaces.ECPublicKey)
        val forged = scriptedChannel(flowOf(Handshake.response(public, otherPsk, public)))
        val guest = SecureChannel(
            forged,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val error = runCatching { guest.handshake() }.exceptionOrNull()
        assertTrue(error is SecureChannelException)
        assertEquals(SecureChannelState.Failed, guest.state.value)
    }

    @Test
    fun `host rejects a guest frame of the wrong kind and sends fail`() = runTest {
        val keyPair = CryptoPrimitives.generateEphemeralKeyPair()
        val public = CryptoPrimitives.encodePublicPoint(keyPair.public as java.security.interfaces.ECPublicKey)
        val sent = mutableListOf<ByteArray>()
        val unexpected = scriptedChannel(flowOf(Handshake.response(public, psk, public))) { sent += it }
        val host = SecureChannel(
            unexpected,
            psk.copyOf(),
            Role.HOST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val error = runCatching { host.handshake() }.exceptionOrNull()
        assertTrue(error is SecureChannelException)
        assertTrue(sent.isNotEmpty())
        assertEquals(SecureChannelState.Failed, host.state.value)
    }

    @Test
    fun `host rejects a malformed handshake frame and sends fail`() = runTest {
        val sent = mutableListOf<ByteArray>()
        val malformed = scriptedChannel(flowOf(byteArrayOf(1, 2, 3))) { sent += it }
        val host = SecureChannel(
            malformed,
            psk.copyOf(),
            Role.HOST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val error = runCatching { host.handshake() }.exceptionOrNull()
        assertTrue(error is SecureChannelException)
        assertTrue(sent.isNotEmpty())
        assertEquals(SecureChannelState.Failed, host.state.value)
    }

    @Test
    fun `handshake error without message reports exception class name`() = runTest {
        val failing = scriptedChannel(flow { throw IllegalStateException() })
        val host = SecureChannel(
            failing,
            psk.copyOf(),
            Role.HOST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val error = runCatching { host.handshake() }.exceptionOrNull()
        assertTrue(error is SecureChannelException)
        assertTrue((error as SecureChannelException).message!!.contains("IllegalStateException"))
    }

    @Test
    fun `corrupt frame on a non link channel fails without touching a link`() = runTest {
        val pair = FakeLinkPair.create()
        var corruptNext = false
        val hostRaw = scriptedChannel(
            kotlinx.coroutines.flow.flow {
                pair.a.incoming.collect { frame ->
                    if (corruptNext) {
                        corruptNext = false
                        val damaged = frame.copyOf()
                        damaged[damaged.lastIndex] = (damaged[damaged.lastIndex].toInt() xor 0xFF).toByte()
                        emit(damaged)
                    } else {
                        emit(frame)
                    }
                }
            },
            onSend = { pair.a.send(it) },
        )
        val host = SecureChannel(
            hostRaw,
            psk.copyOf(),
            Role.HOST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = SecureChannel(
            pair.b,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        backgroundScope.launch { host.handshake() }
        backgroundScope.launch { guest.handshake() }
        runCurrent()
        assertEquals(SecureChannelState.Ready, host.state.value)

        corruptNext = true
        guest.send("hello".toByteArray())
        runCurrent()

        assertEquals(SecureChannelState.Failed, host.state.value)
    }
}
