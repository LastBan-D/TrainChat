package dev.trainchat.crypto

import dev.trainchat.proto.Role
import dev.trainchat.transport.FakeLinkPair
import dev.trainchat.transport.FrameChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Шифрованный канал между двумя «виртуальными телефонами»: рукопожатие по PSK,
 * обмен зашифрованными кадрами и отказ при чужом ключе.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SecureChannelTest {

    private val psk = ByteArray(32) { index -> index.toByte() }

    @Test
    fun `handshake succeeds with matching psk and frames are encrypted`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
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

        val hostJob = launch { host.handshake() }
        val guestJob = launch { guest.handshake() }
        hostJob.join()
        guestJob.join()

        assertEquals(SecureChannelState.Ready, host.state.value)
        assertEquals(SecureChannelState.Ready, guest.state.value)

        assertTrue(runCatching { guest.handshake() }.exceptionOrNull() is IllegalStateException)
        guest.send("secret message".toByteArray())
        val received = withTimeout(1_000) { host.incoming.first() }
        assertArrayEquals("secret message".toByteArray(), received)

        host.send("ответ".toByteArray())
        val reply = withTimeout(1_000) { guest.incoming.first() }
        assertArrayEquals("ответ".toByteArray(), reply)

        host.close()
        guest.close()
    }

    @Test
    fun `cancellation after sealing prevents reuse of the channel counter`() = runTest {
        val pair = FakeLinkPair.create()
        var stall = false
        var closes = 0
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val link = object : dev.trainchat.transport.Link by pair.a {
            override suspend fun send(payload: ByteArray) {
                if (stall) {
                    entered.complete(Unit)
                    kotlinx.coroutines.awaitCancellation()
                }
                pair.a.send(payload)
            }

            override suspend fun close() {
                closes++
                pair.simulateDisconnect()
            }
        }
        val host = SecureChannel(link, psk, Role.HOST, backgroundScope, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        val guest = SecureChannel(pair.b, psk, Role.GUEST, backgroundScope, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        val first = launch { host.handshake() }
        val second = launch { guest.handshake() }
        first.join()
        second.join()
        stall = true
        val sending = launch { host.send(byteArrayOf(1)) }
        entered.await()
        sending.cancel()
        sending.join()

        assertEquals(1, closes)
        assertEquals(SecureChannelState.Failed, host.state.value)
        assertTrue(runCatching { host.send(byteArrayOf(2)) }.exceptionOrNull() is IllegalStateException)
        assertEquals(null, host.incoming.firstOrNull())
        host.close()
        guest.close()
    }

    @Test
    fun `failed sealed write closes link and rejects later send`() = runTest {
        val pair = FakeLinkPair.create()
        var fail = false
        var closes = 0
        val link = object : dev.trainchat.transport.Link by pair.a {
            override suspend fun send(payload: ByteArray) {
                if (fail) throw java.io.IOException("partial write")
                pair.a.send(payload)
            }

            override suspend fun close() {
                closes++
                pair.simulateDisconnect()
            }
        }
        val host = SecureChannel(link, psk, Role.HOST, backgroundScope, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        val guest = SecureChannel(pair.b, psk, Role.GUEST, backgroundScope, workDispatcher = UnconfinedTestDispatcher(testScheduler))
        val first = launch { host.handshake() }
        val second = launch { guest.handshake() }
        first.join()
        second.join()
        fail = true

        assertTrue(runCatching { host.send(byteArrayOf(1)) }.exceptionOrNull() is java.io.IOException)
        assertEquals(1, closes)
        assertEquals(SecureChannelState.Failed, host.state.value)
        assertTrue(runCatching { host.send(byteArrayOf(2)) }.exceptionOrNull() is IllegalStateException)
        host.close()
        guest.close()
    }

    @Test
    fun `channel binding is equal on both sides and unique per handshake`() = runTest {
        suspend fun bind(channelPair: FakeLinkPair): Pair<ByteArray, ByteArray> {
            val host = SecureChannel(
                channelPair.a,
                psk.copyOf(),
                Role.HOST,
                backgroundScope,
                workDispatcher = UnconfinedTestDispatcher(testScheduler),
            )
            val guest = SecureChannel(
                channelPair.b,
                psk.copyOf(),
                Role.GUEST,
                backgroundScope,
                workDispatcher = UnconfinedTestDispatcher(testScheduler),
            )
            val hostJob = launch { host.handshake() }
            val guestJob = launch { guest.handshake() }
            hostJob.join()
            guestJob.join()
            val result = host.channelBinding() to guest.channelBinding()
            host.close()
            guest.close()
            return result
        }

        val first = bind(FakeLinkPair.create())
        val second = bind(FakeLinkPair.create())

        assertTrue(first.first.isNotEmpty())
        assertArrayEquals(first.first, first.second)
        assertFalse(first.first.contentEquals(second.first))
    }

    @Test
    fun `parallel handshake is rejected and caller timeout remains cancellation`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
            psk.copyOf(),
            Role.HOST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val attempt = launch {
            val error = runCatching { withTimeout(100) { host.handshake() } }.exceptionOrNull()
            assertTrue(error is TimeoutCancellationException)
        }
        runCurrent()
        assertEquals(SecureChannelState.Handshaking, host.state.value)
        assertTrue(runCatching { host.handshake() }.exceptionOrNull() is IllegalStateException)
        attempt.join()
        host.close()
        assertEquals(SecureChannelState.Closed, host.state.value)
    }

    @Test
    fun `different psk fails handshake`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
            ByteArray(32) { 1 },
            Role.HOST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = SecureChannel(
            pair.b,
            ByteArray(32) { 2 },
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        var guestError: SecureChannelException? = null
        val guestJob = launch {
            try {
                guest.handshake()
            } catch (error: SecureChannelException) {
                guestError = error
            }
        }

        var hostRejected = false
        try {
            host.handshake()
        } catch (_: SecureChannelException) {
            hostRejected = true
        }

        assertTrue(hostRejected)
        assertEquals(SecureChannelState.Failed, host.state.value)

        guestJob.join()
        assertEquals("гость тоже должен получить отказ", SecureChannelState.Failed, guest.state.value)
        // Хост прислал явный FAIL, а не просто закрыл сокет: это постоянная
        // ошибка, повторять подключение с тем же ключом бессмысленно.
        assertNotNull(guestError)
        val causes = generateSequence<Throwable>(guestError) { it.cause }.toList()
        assertTrue(
            "отказ по ключу не должен выглядеть сетевым обрывом",
            causes.none { it is java.io.IOException },
        )
    }

    @Test
    fun `closed wire during handshake is an io error`() = runTest {
        val closed = object : FrameChannel {
            override val incoming: Flow<ByteArray> = kotlinx.coroutines.flow.emptyFlow()
            override suspend fun send(payload: ByteArray) = Unit
        }
        val guest = SecureChannel(
            closed,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        var error: SecureChannelException? = null
        try {
            guest.handshake()
        } catch (failure: SecureChannelException) {
            error = failure
        }

        assertNotNull(error)
        // Обрыв канала до ответа — временная ошибка: ConnectionManager повторит.
        assertTrue(
            "обрыв должен быть IOException, иначе гость навсегда уйдёт в Failed",
            generateSequence<Throwable>(error) { it.cause }.any { it is java.io.IOException },
        )
    }

    @Test
    fun `plaintext never appears on the wire`() = runTest {
        val pair = FakeLinkPair.create()
        val spy = RecordingChannel(pair.a)
        val host = SecureChannel(
            spy,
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

        val hostJob = launch { host.handshake() }
        val guestJob = launch { guest.handshake() }
        hostJob.join()
        guestJob.join()

        val message = "очень секретный текст".toByteArray()
        guest.send(message)

        // Дожидаемся, пока расшифровка произойдёт, и смотрим сырые байты.
        val decrypted = withTimeout(1_000) { host.incoming.first() }
        assertArrayEquals(message, decrypted)

        val onWire = spy.received.last()
        val containsPlaintext = onWire.toString(Charsets.UTF_8).contains("секретный")
        assertFalse("в эфире не должно быть открытого текста", containsPlaintext)
        assertTrue("шифротекст длиннее исходника на GCM-тег", onWire.size > message.size)
    }

    @Test
    fun `oversized payload is rejected`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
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

        val hostJob = launch { host.handshake() }
        val guestJob = launch { guest.handshake() }
        hostJob.join()
        guestJob.join()

        var rejected = false
        try {
            guest.send(ByteArray(70_000))
        } catch (_: IllegalArgumentException) {
            rejected = true
        }

        assertTrue(rejected)
        host.close()
        guest.close()
    }

    @Test
    fun `send after close is rejected instead of sealing with zeroed key`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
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
        val hostJob = launch { host.handshake() }
        val guestJob = launch { guest.handshake() }
        hostJob.join()
        guestJob.join()

        guest.close()
        var rejected = false
        try {
            guest.send("после close".toByteArray())
        } catch (_: IllegalStateException) {
            rejected = true
        }
        assertTrue("send после close должен быть отклонён", rejected)
        host.close()
    }

    @Test
    fun `plaintext frame is rejected by encryption`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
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

        val hostJob = launch { host.handshake() }
        val guestJob = launch { guest.handshake() }
        hostJob.join()
        guestJob.join()

        // Кто-то шлёт в канал «сырые» байты вместо шифротекста.
        pair.b.send(byteArrayOf(1, 2, 3, 4, 5))
        runCurrent()

        assertEquals(SecureChannelState.Failed, host.state.value)
        host.close()
        guest.close()
    }

    @Test
    fun `close during handshake keeps channel closed and never publishes ready`() = runTest {
        val hanging = object : FrameChannel {
            override val incoming: Flow<ByteArray> = flow { kotlinx.coroutines.awaitCancellation() }
            override suspend fun send(payload: ByteArray) = Unit
        }
        val guest = SecureChannel(
            hanging,
            psk.copyOf(),
            Role.GUEST,
            backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val handshakeJob = launch { runCatching { guest.handshake() } }
        runCurrent()
        assertEquals(SecureChannelState.Handshaking, guest.state.value)

        guest.close()
        runCurrent()
        assertEquals(SecureChannelState.Closed, guest.state.value)

        handshakeJob.cancel()
        runCurrent()
        assertEquals("поздний handshake не должен переводить Closed в Ready/Failed", SecureChannelState.Closed, guest.state.value)
    }

    @Test
    fun `corrupt frame fails the channel closed instead of hanging`() = runTest {
        val pair = FakeLinkPair.create()
        val host = SecureChannel(
            pair.a,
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

        val hostJob = launch { host.handshake() }
        val guestJob = launch { guest.handshake() }
        hostJob.join()
        guestJob.join()

        guest.send("до поломки".toByteArray())
        val ok = withTimeout(1_000) { host.incoming.first() }
        assertArrayEquals("до поломки".toByteArray(), ok)

        // Кто-то шлёт мусор: дальше расшифровывать нельзя (nonce ушёл вперёд).
        pair.b.send(byteArrayOf(9, 9, 9, 9))
        runCurrent()

        assertEquals(SecureChannelState.Failed, host.state.value)

        // Очередь закрыта: следующий подписчик завершается, а не висит вечно.
        val rest = withTimeout(1_000) { host.incoming.firstOrNull() }
        assertEquals("канал должен быть закрыт после битого кадра", null, rest)

        host.close()
        guest.close()
    }
}

/** Обёртка над каналом, запоминающая всё, что реально прошло по проводу. */
private class RecordingChannel(private val delegate: FrameChannel) : FrameChannel {

    val received = mutableListOf<ByteArray>()

    override val incoming: Flow<ByteArray> = flow {
        delegate.incoming.collect { frame ->
            received += frame
            emit(frame)
        }
    }

    override suspend fun send(payload: ByteArray) {
        delegate.send(payload)
    }
}
