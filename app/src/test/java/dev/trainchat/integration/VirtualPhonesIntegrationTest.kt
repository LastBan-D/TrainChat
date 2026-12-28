package dev.trainchat.integration

import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.PagedMemoryStore
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelException
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.proto.SystemEvent
import dev.trainchat.proto.SystemEventKind
import dev.trainchat.sync.SyncEngine
import dev.trainchat.transport.FakeLinkPair
import dev.trainchat.transport.Link
import java.util.Base64
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/**
 * Два «телефона» в одном процессе: реальный шифрованный канал, рукопожатие
 * протокола, чат и переподключение. Никаких телефонов, сети и устройств.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class VirtualPhonesIntegrationTest {

    @Before
    fun installMain() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun restoreMain() {
        Dispatchers.resetMain()
    }

    @Rule
    @JvmField
    val testTimeout: Timeout = Timeout.seconds(120)

    private val psk = ByteArray(32) { it.toByte() }
    private val pskBase64 = Base64.getEncoder().encodeToString(psk)

    private class ConnectedPeer(
        val link: Link,
        val channel: SecureChannel,
        val session: MessageSession,
    )

    private suspend fun TestScope.connectPair(
        hostLink: Link,
        guestLink: Link,
        dispatcher: CoroutineDispatcher,
        hostId: String = "host-device",
        guestId: String = "guest-device",
    ): Pair<ConnectedPeer, ConnectedPeer> {
        val hostChannel = SecureChannel(
            raw = hostLink,
            psk = psk.copyOf(),
            role = Role.HOST,
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guestChannel = SecureChannel(
            raw = guestLink,
            psk = psk.copyOf(),
            role = Role.GUEST,
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )

        // Оба рукопожатия должны идти одновременно: иначе хост будет ждать INIT,
        // а гость ещё даже не запущен — как на реальных телефонах.
        val hostHandshake = launch { hostChannel.handshake() }
        val guestHandshake = launch { guestChannel.handshake() }
        hostHandshake.join()
        guestHandshake.join()

        check(hostChannel.state.value == SecureChannelState.Ready)
        check(guestChannel.state.value == SecureChannelState.Ready)

        val hostSession = MessageSession(
            channel = hostChannel,
            local = DeviceInfo(role = Role.HOST, name = "Pixel", id = hostId),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guestSession = MessageSession(
            channel = guestChannel,
            local = DeviceInfo(role = Role.GUEST, name = "Galaxy", id = guestId),
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )

        hostSession.start()
        guestSession.start()
        runCurrent()

        check(hostSession.state.value == MessageSessionState.Ready)
        check(guestSession.state.value == MessageSessionState.Ready)

        return ConnectedPeer(hostLink, hostChannel, hostSession) to
            ConnectedPeer(guestLink, guestChannel, guestSession)
    }

    @Test
    @Suppress("LongMethod") // Keep the full scenario on one authenticated connection.
    fun `full session between two virtual phones`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        DiagnosticsLog.clear()

        val pair = FakeLinkPair.create()
        val (hostLink, guestLink) = connectPair(pair.a, pair.b, dispatcher)

        val hostTransport = SwitchableTransport(backgroundScope)
        val guestTransport = SwitchableTransport(backgroundScope)
        val hostPeer = checkNotNull(hostLink.session.peer.value)
        val guestPeer = checkNotNull(guestLink.session.peer.value)
        val hostPeerKey = "${hostPeer.id}|${hostPeer.signingKey}"
        val guestPeerKey = "${guestPeer.id}|${guestPeer.signingKey}"
        var hostId = 0
        var guestId = 0

        val hostChat = ChatRepository(
            transport = hostTransport,
            scope = backgroundScope,
            store = PagedMemoryStore(),
            clock = { 1_000L },
            newId = { "h-${++hostId}" },
            localId = "host-device",
            localName = "Pixel",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            storageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
            isConnected = { true },
            currentPeerKey = { hostPeerKey },
        )
        val guestChat = ChatRepository(
            transport = guestTransport,
            scope = backgroundScope,
            store = PagedMemoryStore(),
            clock = { 2_000L },
            newId = { "g-${++guestId}" },
            localId = "guest-device",
            localName = "Galaxy",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
            storageDispatcher = UnconfinedTestDispatcher(testScheduler),
            imageValidator = { true },
            isConnected = { true },
            currentPeerKey = { guestPeerKey },
        )
        hostTransport.attach(hostLink.session)
        guestTransport.attach(guestLink.session)
        hostChat.start()
        guestChat.start()
        hostChat.switchRoom("virtual-room")
        guestChat.switchRoom("virtual-room")
        runCurrent()
        val hostSync = SyncEngine(hostTransport, backgroundScope, isHost = { true })
        val guestSync = SyncEngine(guestTransport, backgroundScope, isHost = { false })
        hostSync.start()
        guestSync.start()
        runCurrent()

        // Текст
        hostChat.send("привет")
        runCurrent()
        assertEquals(
            "сообщения гостя: ${guestChat.messages.value.map { "${it.id}:${it.text}" }}",
            listOf("привет"),
            guestChat.messages.value.map { it.text },
        )

        // Ответ
        val incomingId = guestChat.messages.value.single().id
        guestChat.send("ответ", replyTo = incomingId)
        runCurrent()
        assertTrue(
            "ответ должен дойти до хоста: ${hostChat.messages.value.map { it.text }}",
            hostChat.messages.value.any { !it.isMine },
        )
        val deliveredReply = hostChat.messages.value.first { !it.isMine }
        assertEquals(incomingId, deliveredReply.replyTo)

        // Правка
        val hostMessageId = hostChat.messages.value.first { it.isMine }.id
        hostChat.edit(hostMessageId, "исправлено")
        runCurrent()
        assertTrue(
            "правка должна дойти: ${guestChat.messages.value.map { it.text }}",
            guestChat.messages.value.any { it.text == "исправлено" },
        )
        val editedText = guestChat.messages.value.first { !it.isMine && it.text == "исправлено" }.text
        assertEquals("исправлено", editedText)

        // Печатает
        guestChat.notifyTyping()
        runCurrent()
        assertTrue(hostChat.peerTyping.value)
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(hostChat.peerTyping.value)

        // Фото частями
        hostChat.sendImage("Ф".repeat(90_000), caption = "фото")
        runCurrent()
        assertTrue(
            "фото должно собраться: ${guestChat.messages.value.map { it.imageBase64?.length }}, " +
                "незавершённых: ${guestChat.pendingImageCount()}",
            guestChat.messages.value.any { it.imageBase64 != null },
        )
        val photo = guestChat.messages.value.first { it.imageBase64 != null }
        assertEquals(90_000, photo.imageBase64?.length)
        assertEquals("фото", photo.text)

        // Playback seek travels over the same authenticated two-peer channel.
        hostSync.publish(positionMs = 125_000, playing = false)
        runCurrent()
        assertEquals(125_000L, guestSync.correctionFor(currentPositionMs = 0)?.seekToMs)

        // Удаление своего у обоих
        val guestMessageId = guestChat.messages.value.first { it.text == "ответ" }.id
        guestChat.delete(guestMessageId)
        runCurrent()
        assertTrue(guestChat.messages.value.none { it.id == guestMessageId })
        assertTrue(hostChat.messages.value.none { it.id == guestMessageId })

        // Безопасность: PSK не должен попадать в журнал
        val log = DiagnosticsLog.asText()
        assertFalse(log.contains(pskBase64))
        assertFalse(log.contains("неверный PSK"))

        // Обрыв и новое соединение на той же истории чата
        pair.simulateDisconnect()
        val restored = FakeLinkPair.create()
        val (newHost, newGuest) = connectPair(restored.a, restored.b, dispatcher)
        hostTransport.attach(newHost.session)
        guestTransport.attach(newGuest.session)
        runCurrent()

        hostChat.send("после переподключения")
        runCurrent()
        assertTrue(
            "сообщение после reconnect: ${guestChat.messages.value.map { it.text }}",
            guestChat.messages.value.any { it.text == "после переподключения" },
        )
        assertNotNull(guestChat.messages.value.firstOrNull { it.text == "после переподключения" })
        assertTrue(guestChat.messages.value.any { it.imageBase64 != null })

        hostChat.close()
        guestChat.close()
        hostSync.stop()
        guestSync.stop()
    }

    @Test
    fun `guest cannot spoof system event on host`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val pair = FakeLinkPair.create()
        val (hostLink, guestLink) = connectPair(pair.a, pair.b, dispatcher)

        val hostTransport = SwitchableTransport(backgroundScope)
        val guestTransport = SwitchableTransport(backgroundScope)
        hostTransport.configureLocal("host-device", "Pixel")
        guestTransport.configureLocal("guest-device", "Galaxy")
        val hostChat = ChatRepository(
            transport = hostTransport,
            scope = backgroundScope,
            localId = "host-device",
            localName = "Pixel",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )
        val guestChat = ChatRepository(
            transport = guestTransport,
            scope = backgroundScope,
            localId = "guest-device",
            localName = "Galaxy",
            imageDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        // Хост — настоящий хост: системные события генерирует только он.
        hostTransport.attachHostPeer(hostLink.session)
        guestTransport.attach(guestLink.session)
        hostChat.start()
        guestChat.start()
        runCurrent()

        // Гость шлёт поддельное событие напрямую в транспорт, минуя UI.
        guestTransport.send(SystemEvent(kind = SystemEventKind.Join, actorName = "Взломщик", atMillis = 1))
        runCurrent()
        assertTrue(
            "подделка не должна попасть в историю хоста: ${hostChat.messages.value.map { it.text }}",
            hostChat.messages.value.none { it.isSystem },
        )

        // Легитимное событие хоста по-прежнему доходит до всех.
        hostTransport.broadcastSystem(SystemEventKind.Join, "Galaxy")
        runCurrent()
        assertTrue(
            "событие хоста видно у хоста",
            hostChat.messages.value.any { it.isSystem && it.text.contains("Galaxy") },
        )
        assertTrue(
            "событие хоста доходит до гостя",
            guestChat.messages.value.any { it.isSystem && it.text.contains("Galaxy") },
        )

        hostChat.close()
        guestChat.close()
    }

    @Test
    fun `wrong psk is rejected on both sides`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val pair = FakeLinkPair.create()

        val host = SecureChannel(
            raw = pair.a,
            psk = ByteArray(32) { 1 },
            role = Role.HOST,
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )
        val guest = SecureChannel(
            raw = pair.b,
            psk = ByteArray(32) { 2 },
            role = Role.GUEST,
            scope = backgroundScope,
            workDispatcher = dispatcher,
        )

        val guestResult = async { runCatching { guest.handshake() } }
        val hostError = runCatching { host.handshake() }.exceptionOrNull()
        val guestError = guestResult.await().exceptionOrNull()

        assertTrue(hostError is SecureChannelException)
        assertTrue(guestError is SecureChannelException)
        assertEquals("неверный PSK или тип кадра рукопожатия", hostError?.cause?.message)
        assertEquals("хост отклонил ключ шифрования", guestError?.cause?.message)
        assertEquals(SecureChannelState.Failed, host.state.value)
        assertEquals(SecureChannelState.Failed, guest.state.value)
    }

    @Test
    fun `three peer stress keeps broadcasts aligned and closeAll cancels collectors`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val hostA = FakeLinkPair.create()
        val hostB = FakeLinkPair.create()
        val (hostSessionA, guestSessionA) = connectPair(
            hostA.a,
            hostA.b,
            dispatcher,
            guestId = "guest-one",
        )
        val (hostSessionB, guestSessionB) = connectPair(
            hostB.a,
            hostB.b,
            dispatcher,
            guestId = "guest-two",
        )

        val host = SwitchableTransport(backgroundScope).apply { configureLocal("host-device", "Pixel") }
        val guestOne = SwitchableTransport(backgroundScope).apply { configureLocal("guest-one", "Galaxy") }
        val guestTwo = SwitchableTransport(backgroundScope).apply { configureLocal("guest-two", "Tablet") }
        val receivedOne = mutableListOf<SystemEvent>()
        val receivedTwo = mutableListOf<SystemEvent>()
        val collectOne = backgroundScope.launch { guestOne.incoming.collect { if (it is SystemEvent) receivedOne += it } }
        val collectTwo = backgroundScope.launch { guestTwo.incoming.collect { if (it is SystemEvent) receivedTwo += it } }

        assertTrue(host.attachHostPeer(hostSessionA.session))
        assertTrue(host.attachHostPeer(hostSessionB.session))
        guestOne.attach(guestSessionA.session)
        guestTwo.attach(guestSessionB.session)
        runCurrent()

        kotlinx.coroutines.coroutineScope {
            repeat(75) { index ->
                launch { host.broadcastSystem(SystemEventKind.Join, "Участник $index") }
            }
        }
        runCurrent()

        assertEquals(75, receivedOne.size)
        assertEquals(75, receivedTwo.size)
        assertEquals(receivedOne.map { it.actorName }, receivedTwo.map { it.actorName })
        assertEquals(3, host.participants.value.size)

        hostSessionB.channel.close()
        runCurrent()
        host.broadcastSystem(SystemEventKind.Join, "частичная доставка")
        runCurrent()
        assertEquals(setOf("guest-two"), host.deliveryIssue.value?.failedPeerIds)
        assertEquals(setOf("guest-one"), host.deliveryResult.value?.deliveredPeerIds)

        host.closeAll()
        runCurrent()
        assertTrue(host.participants.value.isEmpty())
        assertEquals(MessageSessionState.Closed, hostSessionA.session.state.value)
        assertEquals(MessageSessionState.Closed, hostSessionB.session.state.value)
        assertEquals(0, host.activePeerJobCountForTest())
        host.broadcastSystem(SystemEventKind.Join, "после закрытия")
        runCurrent()
        assertEquals(76, receivedOne.size)
        assertEquals(75, receivedTwo.size)
        collectOne.cancel()
        collectTwo.cancel()
    }
}
