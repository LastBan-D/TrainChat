package dev.trainchat.proto

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.transport.FakeLinkPair
import dev.trainchat.transport.FrameChannel
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Рукопожатие двух «телефонов» целиком: Hello → проверка версии → Ready,
 * плюс автоматический ответ на Ping и таймаут при молчании собеседника.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageSessionTest {

    private class TrackingDispatcher : CoroutineDispatcher() {
        var dispatchCount = 0

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount += 1
            block.run()
        }
    }

    @Test
    fun `encoding and frame send use the session work dispatcher`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = TrackingDispatcher()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )

        session.send(Typing(active = true))

        assertTrue(dispatcher.dispatchCount > 0)
        assertEquals(Typing(active = true), MessageCodec.decode(pair.b.incoming.first()))

        val dispatchCountAfterText = dispatcher.dispatchCount
        val imageFrame = ChatImageChunk(messageId = "photo", index = 0, total = 1, data = "AAAA")
        session.send(imageFrame)

        assertTrue(dispatcher.dispatchCount > dispatchCountAfterText)
        assertEquals(imageFrame, MessageCodec.decode(pair.b.incoming.first()))
    }

    @Test
    fun `only transport failures before hello are transient`() = runTest {
        for (error in listOf(java.io.IOException(), IllegalStateException())) {
            val channel = object : FrameChannel {
                override val incoming = flow<ByteArray> { throw error }
                override suspend fun send(payload: ByteArray) = Unit
            }
            val session = MessageSession(
                channel = channel,
                local = DeviceInfo(Role.HOST, "Host"),
                scope = backgroundScope,
                workDispatcher = UnconfinedTestDispatcher(testScheduler),
            )
            session.start()
            runCurrent()
            assertEquals(MessageSessionState.Failed, session.state.value)
            assertEquals(error is java.io.IOException, session.isTransientHandshakeFailure)
            session.close()
        }
    }

    @Test
    fun `local signing failure immediately fails the session without retry`() = runTest {
        val session = MessageSession(
            channel = FakeLinkPair.create().a,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            identity = object : DeviceIdentity {
                override fun publicKeyBase64() = "unused"
                override fun sign(data: ByteArray): String = throw java.security.KeyStoreException("private detail")
            },
        )
        session.start()
        runCurrent()
        assertEquals(MessageSessionState.Failed, session.state.value)
        assertFalse(session.isTransientHandshakeFailure)
        assertEquals("local identity unavailable", session.failureReason)
        session.close()
    }

    @Test
    fun `both sides reach ready and learn each other`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(MessageSessionState.Ready, guest.state.value)
        assertEquals("Galaxy S23", host.peer.value?.name)
        assertEquals("Pixel 7", guest.peer.value?.name)
        assertEquals(Role.GUEST, host.peer.value?.role)
    }

    @Test
    fun `incompatible protocol version is rejected`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()

        pair.b.send(
            MessageCodec.encode(
                Hello(protocolVersion = 999, role = Role.GUEST, deviceName = "Ancient"),
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `peer closing socket before hello is a transient failure`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        session.start()
        runCurrent()
        assertEquals(MessageSessionState.Handshaking, session.state.value)

        pair.a.close()
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
        assertTrue("EOF до Hello должен ретраиться, а не быть терминальным отказом", session.isTransientHandshakeFailure)
    }

    @Test
    fun `protocol v3 is rejected instead of downgrading signatures`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()

        pair.b.send(
            MessageCodec.encode(
                Hello(protocolVersion = 3, role = Role.GUEST, deviceName = "Old v3"),
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `silent peer leads to handshake timeout`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            handshakeTimeout = 2.seconds,
        )

        session.start()
        runCurrent()

        advanceTimeBy(3_000)
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `bye marks session as closed by peer`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        guest.send(Bye(reason = CloseReason.RoomClosed))
        runCurrent()

        assertEquals(MessageSessionState.Closed, host.state.value)
        assertNotNull(host.peerClosed.value)
        assertEquals(CloseReason.RoomClosed, host.peerClosed.value)
    }

    @Test
    fun `ping is answered with pong and timestamps`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            clock = { 1_234L },
        )

        session.start()
        runCurrent()
        // Собеседник молчит, но Ping обрабатывается уже во время рукопожатия.
        assertEquals(MessageSessionState.Handshaking, session.state.value)

        pair.b.send(MessageCodec.encode(Ping(nonce = 7L, sentAtNanos = 100L)))
        runCurrent()

        val pong = withTimeout(1_000) {
            pair.b.incoming.map { MessageCodec.decode(it) }.first { it is Pong }
        } as Pong

        assertEquals(7L, pong.nonce)
        assertEquals(1_234L, pong.receivedAtNanos)
        assertEquals(1_234L, pong.sentAtNanos)
    }

    @Test
    fun `bulk receipts match the probe nonce and cancellation releases the slot`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            handshakeTimeout = 60.seconds,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        session.start()
        runCurrent()
        val chunk = ChatImageChunk("photo", 0, 1, "AAAA")
        val receipt = session.sendBulkChunk(chunk)
        assertTrue(MessageCodec.decode(pair.b.incoming.first()) is Hello)
        assertEquals(chunk, MessageCodec.decode(pair.b.incoming.first()))
        assertEquals(receipt.nonce, (MessageCodec.decode(pair.b.incoming.first()) as Ping).nonce)

        val waiting = async { session.awaitBulkReceipt(receipt) }
        pair.b.send(MessageCodec.encode(Pong(receipt.nonce - 1, 0, 0)))
        runCurrent()
        assertFalse(waiting.isCompleted)
        val heartbeat = Pong(Long.MIN_VALUE + 1, 0, 0)
        val heartbeatObserved = async { session.messages.first { it == heartbeat } }
        runCurrent()
        pair.b.send(MessageCodec.encode(heartbeat))
        assertEquals(heartbeat, heartbeatObserved.await())
        assertFalse(waiting.isCompleted)

        val matching = Pong(receipt.nonce, 0, 0)
        val receiptObserved = async { session.messages.first { it == matching } }
        runCurrent()
        pair.b.send(MessageCodec.encode(matching))
        waiting.await()
        assertEquals(matching, receiptObserved.await())

        val second = session.sendBulkChunk(chunk)
        val cancelled = async { session.awaitBulkReceipt(second) }
        runCurrent()
        cancelled.cancelAndJoin()
        val third = session.sendBulkChunk(chunk)
        val timeout = async { runCatching { session.awaitBulkReceipt(third) } }
        advanceTimeBy(15_000L)
        runCurrent()
        assertTrue(timeout.await().exceptionOrNull() is java.io.IOException)
        val fourth = session.sendBulkChunk(chunk)
        val closed = async { runCatching { session.awaitBulkReceipt(fourth) } }
        runCurrent()
        session.close()
        assertTrue(closed.await().exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun `a missing bulk receipt fails a ready session for reconnect`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guestChannel = object : FrameChannel by pair.b {
            override suspend fun send(payload: ByteArray) {
                if (MessageCodec.decode(payload) !is Pong) pair.b.send(payload)
            }
        }
        val guest = MessageSession(
            channel = guestChannel,
            local = DeviceInfo(Role.GUEST, "Guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(MessageSessionState.Ready, guest.state.value)

        val receipt = host.sendBulkChunk(ChatImageChunk("photo", 0, 1, "AAAA"))
        val waiting = async { runCatching { host.awaitBulkReceipt(receipt) } }
        advanceTimeBy(14_999L)
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)
        assertFalse(waiting.isCompleted)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(waiting.await().exceptionOrNull() is java.io.IOException)
        assertEquals(MessageSessionState.Failed, host.state.value)
        assertNull(host.peerClosed.value)
        host.close()
        guest.close()
    }

    @Test
    fun `welcome is accepted only from host role`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)
        // Подтверждения ещё не было.
        assertFalse(host.welcomeReceived.value)
        assertFalse(guest.welcomeReceived.value)

        // Гость не может перезаписать имя/медиа хоста, прислав Welcome на хост:
        // Welcome — подтверждение хоста, хост его игнорирует.
        guest.send(Welcome(deviceName = "Fake host"))
        host.send(Welcome(deviceName = "Pixel 7"))
        runCurrent()

        assertFalse(host.welcomeReceived.value)
        assertEquals("Galaxy S23", host.peer.value?.name)
        assertTrue(guest.welcomeReceived.value)
        assertEquals("Pixel 7", guest.peer.value?.name)
        // Само подтверждение не роняет и не переключает сессию.
        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(MessageSessionState.Ready, guest.state.value)
    }

    @Test
    fun `media update changes peer media only after transport verification`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)
        assertNull(host.peer.value?.media)

        val received = mutableListOf<Message>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            host.messages.collect { received += it }
        }
        val media = MediaInfo(
            name = "film.mp4",
            sizeBytes = 1_000_000L,
            durationMs = 60_000L,
            sha256 = "abc",
        )
        // MediaUpdate(requestAnchor=false) тоже обязан дойти до транспорта:
        // именно там проверяется подпись, а не в MessageSession.
        guest.send(MediaUpdate(media = media, requestAnchor = false))
        runCurrent()

        assertEquals(listOf<Message>(MediaUpdate(media = media, requestAnchor = false)), received)
        assertNull("неподписанный MediaUpdate не меняет медиа до проверки", host.peer.value?.media)
        assertEquals("Galaxy S23", host.peer.value?.name)
        assertEquals(MessageSessionState.Ready, host.state.value)

        // Транспорт после успешной проверки подписи публикует медиа в сессию.
        host.updatePeerMedia(media)
        assertEquals(media, host.peer.value?.media)
        collector.cancel()
    }

    @Test
    fun `welcome refreshes media changed during approval`() = runTest {
        val pair = FakeLinkPair.create()
        val old = MediaInfo(
            name = "old.mp4",
            sizeBytes = 1_000_000L,
            durationMs = 60_000L,
            sha256 = "a".repeat(64),
        )
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", media = old, id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()
        // Hello несёт снимок медиа на момент подключения.
        assertEquals(old, guest.peer.value?.media)
        val helloSigningKey = guest.peer.value?.signingKey
        assertTrue(!helloSigningKey.isNullOrBlank())

        // За время одобрения хост подготовил/сменил другое видео.
        val new = old.copy(name = "new.mp4", sha256 = "b".repeat(64))
        host.send(Welcome(deviceName = "Pixel 7", media = new))
        runCurrent()

        assertTrue(guest.welcomeReceived.value)
        assertEquals(new, guest.peer.value?.media)
        assertEquals("Pixel 7", guest.peer.value?.name)
        assertEquals("host", guest.peer.value?.id)
        assertEquals(helloSigningKey, guest.peer.value?.signingKey)
    }

    @Test
    fun `protocol error from peer fails the session`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()
        assertEquals(MessageSessionState.Handshaking, session.state.value)

        pair.b.send(MessageCodec.encode(ProtocolError(code = "banned")))
        runCurrent()

        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `long device name is trimmed when sent`() = runTest {
        val pair = FakeLinkPair.create()
        val longName = "Пиксель".repeat(MAX_DEVICE_NAME_CHARS) // длиннее лимита
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, longName),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        // Имя обрезается при отправке (take(MAX_DEVICE_NAME_CHARS)).
        assertEquals(MAX_DEVICE_NAME_CHARS, host.peer.value?.name?.length)
        assertEquals(longName.take(MAX_DEVICE_NAME_CHARS), host.peer.value?.name)
    }

    @Test
    fun `long incoming device fields are trimmed on receive`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()

        // Кадр от «чужой» стороны: все поля длиннее лимитов из MessageSession.
        val longId = "d".repeat(MAX_DEVICE_ID_CHARS + 8)
        val longToken = "t".repeat(MAX_AUTH_TOKEN_CHARS + 8)
        val key = dev.trainchat.crypto.SoftwareDeviceIdentity.publicKeyBase64()
        val proof = dev.trainchat.crypto.SoftwareDeviceIdentity.sign(
            dev.trainchat.crypto.MessageSigner.helloPayload(
                roomId = "",
                deviceId = longId,
                authToken = longToken,
                role = Role.GUEST.name,
            ),
        )
        pair.b.send(
            MessageCodec.encode(
                Hello(
                    protocolVersion = PROTOCOL_VERSION,
                    role = Role.GUEST,
                    deviceName = "x".repeat(MAX_DEVICE_NAME_CHARS + 16),
                    deviceId = longId,
                    authToken = longToken,
                    signingKey = key,
                    keyProof = proof,
                ),
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Ready, session.state.value)
        val peer = session.peer.value
        assertNotNull(peer)
        assertEquals(MAX_DEVICE_NAME_CHARS, peer!!.name.length)
        assertEquals(MAX_DEVICE_ID_CHARS, peer.id.length)
        assertEquals(MAX_AUTH_TOKEN_CHARS, peer.authToken.length)
    }

    @Test
    fun `malformed handshake ends the session`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()
        assertEquals(MessageSessionState.Handshaking, session.state.value)

        pair.b.send(byteArrayOf())
        runCurrent()
        assertEquals(MessageSessionState.Failed, session.state.value)
    }

    @Test
    fun `hello requires opposite roles`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val first = MessageSession(pair.a, DeviceInfo(Role.HOST, "First"), backgroundScope, workDispatcher = dispatcher)
        val second = MessageSession(pair.b, DeviceInfo(Role.HOST, "Second"), backgroundScope, workDispatcher = dispatcher)
        first.start()
        second.start()
        withTimeout(1_000) {
            first.state.first { it == MessageSessionState.Failed }
            second.state.first { it == MessageSessionState.Failed }
        }
    }

    @Test
    fun `close is idempotent`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        runCurrent()

        session.close()
        // Повторный вызов не должен падать и не должен менять состояние.
        session.close()
        assertEquals(MessageSessionState.Closed, session.state.value)
    }

    @Test
    fun `second start does not create another session`() = runTest {
        val pair = FakeLinkPair.create()
        val session = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        session.start()
        // Повторный start() игнорируется: job уже запущен.
        session.start()
        runCurrent()

        assertEquals(MessageSessionState.Handshaking, session.state.value)

        // Ровно один Hello уходит в канал: второго кадра от сессии нет.
        val firstFrame = withTimeout(1_000) { pair.b.incoming.first() }
        assertNotNull(firstFrame)
        assertTrue("первый кадр — Hello", MessageCodec.decode(firstFrame) is Hello)
        assertNull(withTimeoutOrNull(500) { pair.b.incoming.first() })
    }

    @Test
    fun `host hello does not contain auth token`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", authToken = "h".repeat(64)),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        runCurrent()

        // Гостя в паре нет: читаем кадр прямо с провода, чтобы проверить поле
        // Hello, а не его производную в DeviceInfo.
        val hello = withTimeout(1_000) {
            pair.b.incoming.map { MessageCodec.decode(it) }.first { it is Hello }
        } as Hello

        assertEquals(Role.HOST, hello.role)
        assertNull(
            "хост не должен раскрывать install-секрет в Hello",
            hello.authToken,
        )
    }

    @Test
    fun `guest hello carries its auth token to the host`() = runTest {
        val pair = FakeLinkPair.create()
        val token = "g".repeat(64)
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", authToken = token),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        host.start()
        guest.start()
        runCurrent()

        // Гостевой токен нужен хосту для approve/reconnect и доходит целиком.
        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(token, host.peer.value?.authToken)
    }

    @Test
    fun `signed hello proves key possession on both sides`() = runTest {
        val pair = FakeLinkPair.create()
        val key = dev.trainchat.crypto.SoftwareDeviceIdentity.publicKeyBase64()
        val room = "room-1"

        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = room,
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest", authToken = "t"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = room,
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(MessageSessionState.Ready, guest.state.value)
        assertEquals(key, host.peer.value?.signingKey)
        assertEquals(key, guest.peer.value?.signingKey)
    }

    @Test
    fun `hello proof is bound to the handshake transcript`() = runTest {
        val pair = FakeLinkPair.create()

        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
            channelBinding = byteArrayOf(1, 2, 3),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
            // Proof из другого handshake не должен подойти к этому каналу.
            channelBinding = byteArrayOf(4, 5, 6),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Failed, host.state.value)
        assertEquals(MessageSessionState.Failed, guest.state.value)
    }

    @Test
    fun `replayed hello after ready fails the session`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
        )
        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)

        guest.send(
            Hello(
                role = Role.GUEST,
                deviceName = "Galaxy S23",
                deviceId = "guest",
                signingKey = "key",
                keyProof = "proof",
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Failed, host.state.value)
    }

    @Test
    fun `hello with mismatched pinned host key is rejected`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
            pinnedPeerSigningKey = "другой-ключ",
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Failed, guest.state.value)
    }

    @Test
    fun `hello with matching pinned host key is accepted`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
            pinnedPeerSigningKey = dev.trainchat.crypto.SoftwareDeviceIdentity.publicKeyBase64(),
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, guest.state.value)
    }

    @Test
    fun `hello with a proof for another room is rejected`() = runTest {
        val pair = FakeLinkPair.create()

        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            roomId = "room-1",
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest", authToken = "t"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
            // Proof подписывает именно эту комнату: хост с room-1 его отвергнет.
            roomId = "room-2",
        )

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Failed, host.state.value)
    }

    @Test
    fun `roster received before welcome is delivered after welcome`() = runTest {
        val pair = FakeLinkPair.create()
        val host = MessageSession(
            channel = pair.a,
            local = DeviceInfo(Role.HOST, "Pixel 7", id = "host"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guest = MessageSession(
            channel = pair.b,
            local = DeviceInfo(Role.GUEST, "Galaxy S23", id = "guest"),
            scope = backgroundScope,
            workDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        host.start()
        guest.start()
        runCurrent()
        assertEquals(MessageSessionState.Ready, host.state.value)

        val roster = RoomParticipants(
            listOf(
                Participant(id = "host", name = "Pixel 7", isHost = true),
                Participant(id = "guest", name = "Galaxy S23", isHost = false),
            ),
        )
        // Продовый порядок старого хоста: состав мог прийти раньше Welcome.
        host.send(roster)
        host.send(Welcome(deviceName = "Pixel 7"))
        runCurrent()

        val received = withTimeout(1_000) { guest.roster.first() }
        assertEquals(listOf("host", "guest"), received.participants.map { it.id })
    }
}
