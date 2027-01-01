package dev.trainchat.connect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.ConnectionObserver
import dev.trainchat.di.isCurrentNotificationSession
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpClient
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import dev.trainchat.sync.SyncEngine
import dev.trainchat.transport.FrameChannel
import dev.trainchat.transport.Link
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Реальный TCP между двумя ConnectionManager в одном процессе.
 *
 * Это не эмулятор и не Android-устройство, но проверяет настоящий сокет,
 * handshake, `Bye` и переход гостя в `RoomClosed` без «вечного» reconnect.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@Suppress("LargeClass")
class ConnectionManagerTest {
    // Реальные сокеты: на медленном CI одного внутреннего withTimeout может
    // не хватить, общий предохранитель — 60 с на весь тест.
    @Rule
    @JvmField
    val testTimeout: Timeout = Timeout.seconds(60)

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private var host: ConnectionManager? = null
    private var guest: ConnectionManager? = null
    private val extraManagers = mutableListOf<ConnectionManager>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        host?.disconnect()
        guest?.disconnect()
        extraManagers.forEach { it.disconnect() }
        extraManagers.clear()
        scope.cancel()
    }

    @Test
    fun `missing nearby permission prevents hosting`() = runBlocking {
        val manager = ConnectionManager(
            context,
            scope,
            "Host",
            SwitchableTransport(scope),
            openLink = ::loopbackLink,
        )
        host = manager

        manager.startHosting()
        withTimeout(5_000) { manager.failure.first { it != null } }

        assertEquals(null, manager.pairing.value)
        assertEquals(context.getString(dev.trainchat.R.string.connection_wifi_permission), manager.error.value)
    }

    @Test
    fun `failure after server start closes listening socket`() = runBlocking {
        val probe = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val port = probe.localPort
        probe.close()
        val failingIdentity = object : dev.trainchat.crypto.DeviceIdentity {
            override fun publicKeyBase64(): String = throw IllegalStateException("keystore unavailable")
            override fun sign(data: ByteArray): String = throw IllegalStateException("keystore unavailable")
        }
        val manager = ConnectionManager(
            context,
            scope,
            "Host",
            SwitchableTransport(scope),
            localDeviceId = "host-id",
            identity = failingIdentity,
            openLink = ::loopbackLink,
        )
        host = manager
        val restore = PairingPayload(
            port = port,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
            displayName = "Host",
        )
        manager.startLoopback(restore = restore, port = port, bindHost = "127.0.0.1")
        withTimeout(5_000) { manager.status.first { it == ConnectionStatus.Failed } }

        withTimeout(2_000) {
            while (true) {
                val bindable = runCatching {
                    java.net.ServerSocket().use { socket ->
                        socket.bind(java.net.InetSocketAddress("127.0.0.1", port))
                    }
                }.isSuccess
                if (bindable) break
                delay(20)
            }
        }
        assertEquals(ConnectionStatus.Failed, manager.status.value)
    }

    @Test
    fun `terminal host failure releases pending handshake socket and admission slots`() = runBlocking {
        val manager = ConnectionManager(
            context,
            scope,
            "Host",
            SwitchableTransport(scope),
            localDeviceId = "host-id",
            openLink = ::loopbackLink,
        )
        host = manager
        manager.startLoopback(port = 0, bindHost = "127.0.0.1")
        val payload = withTimeout(5_000) { manager.pairing.first { it != null } }!!
        val attemptGeneration = manager.generationForTest()

        java.net.Socket(payload.hostAddress, payload.port).use { client ->
            client.soTimeout = 2_000
            val input = client.getInputStream()
            withTimeout(5_000) {
                while (manager.peerJobCountForTest() == 0 || manager.preAuthSlotCountForTest() == 0) delay(10)
            }
            assertTrue(manager.peerJobCountForTest() > 0)
            assertTrue(manager.preAuthSlotCountForTest() > 0)
            manager.failForTest(IllegalStateException("terminal host failure"), attemptGeneration)
            withTimeout(5_000) {
                while (manager.peerJobCountForTest() != 0 || manager.preAuthSlotCountForTest() != 0) delay(10)
            }

            assertEquals(ConnectionStatus.Failed, manager.status.value)
            assertNotNull(manager.failure.value)
            val socketClosed = runCatching { input.read() }.fold(
                onSuccess = { it == -1 },
                onFailure = { true },
            )
            assertTrue("terminal failure closes the accepted socket", socketClosed)
        }

        withTimeout(2_000) {
            while (runCatching {
                    java.net.ServerSocket().use { socket ->
                        socket.bind(java.net.InetSocketAddress("127.0.0.1", payload.port))
                    }
                }.isFailure
            ) {
                delay(20)
            }
        }
    }

    @Test
    fun `room remains connected when local address inventory refreshes`() = runBlocking {
        val roomAddress = AtomicReference("127.0.0.1")
        val hostManager = ConnectionManager(
            context,
            scope,
            "Host",
            SwitchableTransport(scope),
            openLink = ::loopbackLink,
        )
        val guestManager = ConnectionManager(context, scope, "Guest", SwitchableTransport(scope), openLink = ::loopbackLink)
        host = hostManager
        guest = guestManager

        hostManager.startLoopback(port = 0)
        val payload = withTimeout(5_000) { hostManager.pairing.first { it != null } }!!
        val port = payload.port
        assertEquals("127.0.0.1", payload.hostAddress)

        guestManager.joinAt(payload, "127.0.0.1")
        withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
        withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }

        roomAddress.set("127.0.0.2")
        assertEquals(ConnectionStatus.Connected, guestManager.status.value)
        assertEquals(ConnectionStatus.Connected, hostManager.status.value)
        assertEquals(port, hostManager.pairing.value?.port)
    }

    @Test
    fun `host closeRoom delivers bye and stops guest reconnect`() {
        runBlocking {
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) {
                    kotlinx.coroutines.delay(20)
                }
                hostManager.pairing.value
            }
            assertNotNull(payload)

            guestManager.joinAt(payload!!, "127.0.0.1")
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Connected } }

            hostManager.closeRoom()

            withTimeout(5_000) {
                guestManager.status.first { it == ConnectionStatus.RoomClosed }
            }
            assertEquals(ConnectionStatus.RoomClosed, guestManager.status.value)
            assertEquals(
                context.getString(dev.trainchat.R.string.connection_room_closed_by_host),
                guestManager.error.value,
            )

            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Idle } }
        }
    }

    @Test
    fun `guest closeRoom closes host room too`() {
        runBlocking {
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) {
                    kotlinx.coroutines.delay(20)
                }
                hostManager.pairing.value!!
            }

            guestManager.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }

            guestManager.closeRoom()

            // В сценарии двух телефонов явное «Отключиться» гостя закрывает
            // комнату и у ведущего, а не оставляет её в режиме ожидания.
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Idle } }
            assertEquals(ConnectionStatus.Idle, hostManager.status.value)
        }
    }

    @Test
    fun `guest pins host key from v5 qr and reconnects with legacy history payload`() {
        runBlocking {
            SettingsStore.init(context)
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) { hostManager.pairing.first { it != null }!! }
            val hostKey = payload.hostSigningKey
            assertNotNull("QR v5 должен содержать ключ хоста", hostKey)

            guestManager.joinAt(payload.copy(hostAddress = "192.0.2.1"), "127.0.0.1")
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            assertEquals(payload, guestManager.lastPayload.value)
            val roomId = dev.trainchat.crypto.RoomId.signingIdOfPsk(payload.psk())
            assertEquals(hostKey, SettingsStore.pinnedHostKey(roomId))

            // Имитируем старую запись «Недавних комнат» 2.4.0 без hostSigningKey.
            guestManager.disconnect()
            withTimeout(5_000) { guestManager.status.first { it == ConnectionStatus.Idle } }
            guestManager.joinAt(payload.copy(hostSigningKey = null), "127.0.0.1")
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            assertEquals(hostKey, SettingsStore.pinnedHostKey(roomId))
        }
    }

    @Test
    fun `host approves guest before connected`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(payload, "127.0.0.1")

            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            assertNotNull(hostManager.joinRequest.value)
            hostManager.approveJoin(true)

            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.Connected }
            }
            withTimeout(5_000) {
                guestManager.status.first { it == ConnectionStatus.Connected }
            }
        }
    }

    @Test
    fun `host rejects guest`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(payload, "127.0.0.1")

            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(false)

            withTimeout(5_000) {
                guestManager.status.first { it == ConnectionStatus.Failed }
            }
            assertEquals(
                context.getString(dev.trainchat.R.string.connection_join_rejected_by_host),
                guestManager.error.value,
            )
        }
    }

    @Test
    fun `wrong psk fails guest and host stays open`() {
        runBlocking {
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            val badPsk = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 0x7F })
            guestManager.joinAt(payload.copy(pskBase64 = badPsk), "127.0.0.1")

            withTimeout(10_000) {
                guestManager.status.first { it == ConnectionStatus.Failed }
            }
            assertEquals(ConnectionStatus.Failed, guestManager.status.value)
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.Hosting }
            }
        }
    }

    @Test
    fun `failed additional handshake preserves connected peer media`() {
        runBlocking {
            val media = MediaInfo(
                name = "film.mp4",
                sizeBytes = 1_000_000L,
                durationMs = 60_000L,
                sha256 = "a".repeat(64),
            )
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                openLink = ::loopbackLink,
            )
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-one",
                SwitchableTransport(scope),
                localDeviceId = "guest-one-id",
                localMedia = { media },
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            val payload = withTimeout(5_000) { hostManager.pairing.first { it != null } }!!
            guestManager.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) {
                hostManager.peer.first { it?.media == media && it.signingKey.isNotBlank() }
            }

            val badManager = ConnectionManager(
                context,
                scope,
                "bad",
                SwitchableTransport(scope),
                localDeviceId = "bad-id",
                openLink = ::loopbackLink,
            )
            extraManagers += badManager
            val badPsk = Base64.getEncoder().encodeToString(ByteArray(32) { 0x7F })
            DiagnosticsLog.clear()
            badManager.joinAt(payload.copy(pskBase64 = badPsk), "127.0.0.1")
            withTimeout(10_000) { badManager.status.first { it == ConnectionStatus.Failed } }
            // The host records rejection after cleaning up the rejected session.
            withTimeout(10_000) {
                DiagnosticsLog.entries.first { lines -> lines.any { "хост: гость отклонён" in it } }
            }

            assertEquals(ConnectionStatus.Connected, hostManager.status.value)
            assertEquals(media, hostManager.peer.value?.media)
            assertTrue(hostManager.peer.value?.signingKey?.isNotBlank() == true)
            assertEquals(media, hostManager.mediaForPeer("guest-one-id"))
        }
    }

    @Test
    fun `approved guest reconnects without second approval`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-pc",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(payload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

            // Обрыв: гость переподключается тем же устройством.
            guestManager.disconnect()
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            guestManager.joinAt(payload, "127.0.0.1")

            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            assertEquals(
                "повторное подтверждение уже известного гостя не требуется",
                ConnectionStatus.Connected,
                hostManager.status.value,
            )
            assertEquals("диалог подтверждения не должен появляться", null, hostManager.joinRequest.value)
        }
    }

    @Test
    fun `unknown guest with another id still needs approval`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val firstGuest = ConnectionManager(
                context,
                scope,
                "guest-one",
                SwitchableTransport(scope),
                localDeviceId = "guest-one-id",
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = firstGuest

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            firstGuest.joinAt(payload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            firstGuest.disconnect()
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }

            // Другое устройство (другой id) не должно проскочить без согласия.
            val secondGuest = ConnectionManager(
                context,
                scope,
                "guest-two",
                SwitchableTransport(scope),
                localDeviceId = "guest-two-id",
                openLink = ::loopbackLink,
            )
            guest = secondGuest
            secondGuest.joinAt(payload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            assertEquals(
                "новый гость обязан ждать подтверждения",
                ConnectionStatus.WaitingApproval,
                hostManager.status.value,
            )
            assertNotNull(hostManager.joinRequest.value)
        }
    }

    @Test
    fun `guest with short authToken needs approval again after reconnect`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            // Токен короче 32 символов не считается секретом установки:
            // хост не должен запоминать его в approvedGuestTokens.
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-pc",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                authToken = "a".repeat(31),
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(payload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

            // Обрыв: тот же гость переподключается тем же коротким токеном.
            guestManager.disconnect()
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            guestManager.joinAt(payload, "127.0.0.1")

            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            assertEquals(
                "короткий authToken не должен считаться одобренным",
                ConnectionStatus.WaitingApproval,
                hostManager.status.value,
            )
            assertNotNull("гость с коротким токеном обязан ждать подтверждения", hostManager.joinRequest.value)
        }
    }

    @Test
    fun `guest with exactly 32 char authToken reconnects without second approval`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            // Граница условия `length >= 32`: ровно 32 символа — уже секрет
            // установки, хост запоминает его после первого подтверждения.
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-pc",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                authToken = "b".repeat(32),
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(payload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

            // Обрыв: повторного подтверждения не требуется.
            guestManager.disconnect()
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            guestManager.joinAt(payload, "127.0.0.1")

            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            assertEquals(
                "подтверждение токена длиной 32 символа действует для переподключения",
                ConnectionStatus.Connected,
                hostManager.status.value,
            )
            assertEquals("диалог подтверждения не должен появляться", null, hostManager.joinRequest.value)
        }
    }

    @Test
    fun `host does not disclose its install token to guest`() {
        runBlocking {
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

            // Гость видит у собеседника пустой authToken: install-секрет хоста
            // не должен уезжать в Hello ни в какой момент сессии.
            assertEquals(
                "хост не должен раскрывать свой install-токен гостю",
                "",
                guestManager.peer.value?.authToken,
            )
        }
    }

    @Test
    fun `new room requires approval again for previously approved guest`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-pc",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val firstPayload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(firstPayload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

            // Смена комнаты: новый startHosting без restore даёт новый PSK,
            // reset() чистит approvedGuestTokens, а токен гостя пересчитывается
            // от нового PSK — старое одобрение не действует.
            hostManager.closeRoom()
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Idle } }
            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val secondPayload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            assertNotEquals("новая комната должна получить другой psk", firstPayload, secondPayload)

            guestManager.joinAt(secondPayload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            assertNotNull(
                "гость прежней комнаты обязан ждать подтверждения",
                hostManager.joinRequest.value,
            )
        }
    }

    @Test
    fun `reopening the same room requires approval again`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-pc",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guestManager

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val firstPayload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) delay(20)
                hostManager.pairing.value!!
            }
            guestManager.joinAt(firstPayload, "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.WaitingApproval } }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

            hostManager.closeRoom()
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Idle } }
            withTimeout(5_000) { guestManager.status.first { it == ConnectionStatus.RoomClosed } }

            // Возвращаем ту же комнату (тот же PSK и токен гостя): карта
            // одобрений должна быть очищена вместе с прошлым хостингом.
            hostManager.startLoopback(restore = firstPayload, port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val secondPayload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) delay(20)
                hostManager.pairing.value!!
            }
            assertTrue(
                "restore должен сохранить PSK комнаты",
                firstPayload.psk().contentEquals(secondPayload.psk()),
            )

            guestManager.joinAt(secondPayload, "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.WaitingApproval } }
            assertNotNull(
                "одобрение прошлого хостинга не должно переноситься на новый",
                hostManager.joinRequest.value,
            )
        }
    }

    @Test
    fun `another install with the same device id still needs approval`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            // Две «установки» с одинаковым id устройства: approve привязан
            // к токену, а не к id — чужой токен не должен проскочить.
            val firstGuest = ConnectionManager(
                context,
                scope,
                "guest-one",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                authToken = "a".repeat(32),
                openLink = ::loopbackLink,
            )
            val secondGuest = ConnectionManager(
                context,
                scope,
                "guest-two",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
                authToken = "b".repeat(32),
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = firstGuest

            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(5_000) {
                while (hostManager.pairing.value == null) kotlinx.coroutines.delay(20)
                hostManager.pairing.value!!
            }
            firstGuest.joinAt(payload, "127.0.0.1")
            withTimeout(5_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
            firstGuest.disconnect()
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }

            // Тот же id устройства, но токен другой установки: повторного
            // молчаливого входа быть не должно.
            guest = secondGuest
            secondGuest.joinAt(payload, "127.0.0.1")
            val request = withTimeout(5_000) {
                hostManager.joinRequest.first { it?.peer?.name == "guest-two" }
            }
            assertEquals("guest-id", request?.peer?.id)
        }
    }

    @Test
    fun `an approved guest that changes device id needs approval again`() = runBlocking {
        val hostManager = ConnectionManager(context, scope, "Host", SwitchableTransport(scope), requireApproval = true, openLink = ::loopbackLink)
        val token = "c".repeat(32)
        val original = ConnectionManager(
            context,
            scope,
            "Original",
            SwitchableTransport(scope),
            localDeviceId = "first-id",
            authToken = token,
            openLink = ::loopbackLink,
        )
        val changed = ConnectionManager(
            context,
            scope,
            "Changed",
            SwitchableTransport(scope),
            localDeviceId = "second-id",
            authToken = token,
            openLink = ::loopbackLink,
        )
        host = hostManager
        guest = original
        extraManagers.add(changed)

        hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
        val payload = withTimeout(5_000) { hostManager.pairing.first { it != null } }!!
        original.joinAt(payload, "127.0.0.1")
        withTimeout(5_000) { hostManager.joinRequest.first { it?.peer?.id == "first-id" } }
        hostManager.approveJoin(true)
        withTimeout(10_000) { original.status.first { it == ConnectionStatus.Connected } }
        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
        original.disconnect()
        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }

        changed.joinAt(payload, "127.0.0.1")
        val request = withTimeout(5_000) { hostManager.joinRequest.first { it?.peer?.id == "second-id" } }
        assertEquals("Changed", request?.peer?.name)
    }

    @Test
    fun `host scoped token is stable per host and differs across hosts`() {
        val first = SettingsStore.hostScopedToken("room-host-a")
        val again = SettingsStore.hostScopedToken("room-host-a")
        val anotherHost = SettingsStore.hostScopedToken("room-host-b")

        assertEquals("токен одного хоста должен быть детерминированным", first, again)
        assertNotEquals("токены разных хостов должны различаться", first, anotherHost)
        assertTrue(
            "токен — hex-строка не короче 32 символов",
            first.length >= 32 && first.all { it in "0123456789abcdef" },
        )
    }

    @Test
    fun `host scoped token of another install differs for the same host`() {
        val hostId = "room-host-a"
        val thisInstall = SettingsStore.hostScopedToken("install-secret-0001", hostId)
        val anotherInstall = SettingsStore.hostScopedToken("install-secret-0002", hostId)

        assertNotEquals(
            "токен чужой установки не должен совпадать с нашим",
            thisInstall,
            anotherInstall,
        )
        // Но внутри одной установки он воспроизводим: гость шлёт его
        // при каждом переподключении в ту же комнату.
        assertEquals(thisInstall, SettingsStore.hostScopedToken("install-secret-0001", hostId))
    }

    @Test
    fun `stale disconnect for same room code cannot close new join`() = runBlocking {
        val manager = ConnectionManager(
            context,
            scope,
            "Host",
            SwitchableTransport(scope),
            openLink = ::loopbackLink,
        )
        extraManagers += manager
        val payload = restorePayload("Host")

        // Two separate joins with the exact same room code / payload.
        manager.join(payload)
        val firstSession = manager.sessionInstanceId.value
        assertNotNull(firstSession)
        manager.disconnect()

        manager.join(payload)
        val secondSession = manager.sessionInstanceId.value
        assertNotNull(secondSession)
        assertNotEquals("new join must get a fresh session instance id", firstSession, secondSession)

        // The disconnect action captured from the previous join is stale even
        // though the stable room id derived from the payload is identical.
        assertFalse(isCurrentNotificationSession(firstSession, secondSession, inactive = false))
        assertTrue(isCurrentNotificationSession(secondSession, secondSession, inactive = false))
        assertFalse(isCurrentNotificationSession(secondSession, secondSession, inactive = true))
        assertFalse(isCurrentNotificationSession(null, secondSession, inactive = false))
        assertFalse(isCurrentNotificationSession("", secondSession, inactive = false))
        manager.disconnect()
    }

    // Port 0: ОС назначает эфемерный при bind, фактический уходит в
    // опубликованный payload (см. startHosting) — окна между probe
    // и повторным bind больше нет.
    private fun restorePayload(name: String): PairingPayload = PairingPayload(
        port = 0,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
        displayName = name,
    )

    /**
     * Ссылка, у которой первый `send` блокируется до [gate]: отмена корутины
     * не прерывает блокирующее ожидание, поэтому старая попытка гарантированно
     * доигрывает `finally` уже после установки новой сессии.
     */
    private class GatedLink(
        private val delegate: Link,
        private val gate: CountDownLatch,
    ) : Link {
        val closed = CompletableDeferred<Unit>()

        override val incoming: Flow<ByteArray>
            get() = delegate.incoming

        override suspend fun send(payload: ByteArray) {
            gate.await(10, TimeUnit.SECONDS)
            delegate.send(payload)
        }

        override suspend fun close() {
            delegate.close()
            closed.complete(Unit)
        }
    }

    @Test
    fun `late handshake of stale attempt does not close new session`() = runBlocking {
        val hostTransport = SwitchableTransport(scope)
        val guestTransport = SwitchableTransport(scope)
        val hostManager = ConnectionManager(
            context,
            scope,
            "host-pc",
            hostTransport,
            localDeviceId = "host-id",
            openLink = ::loopbackLink,
        )
        val gate = CountDownLatch(1)
        val attempts = AtomicInteger(0)
        val gatedRef = AtomicReference<GatedLink?>(null)
        val guestManager = ConnectionManager(
            context,
            scope,
            "guest-pc",
            guestTransport,
            localDeviceId = "guest-id",
            openLink = { payload ->
                val link = TcpClient.connect("127.0.0.1", payload.port)
                if (attempts.getAndIncrement() == 0) {
                    GatedLink(link, gate).also { gatedRef.set(it) }
                } else {
                    link
                }
            },
        )
        host = hostManager
        guest = guestManager

        var signingDomain = ""
        val guestChat = ChatRepository(
            guestTransport,
            scope,
            localId = "guest-id",
            localName = "Guest",
            signingRoomId = { signingDomain },
        )
        val hostChat = ChatRepository(
            hostTransport,
            scope,
            localId = "host-id",
            localName = "Host",
            signingRoomId = { signingDomain },
        )
        guestChat.start()
        hostChat.start()
        guestChat.switchRoom("observer-room")
        hostChat.switchRoom("observer-room")
        val guestSync = SyncEngine(guestTransport, scope, isHost = { false })
        val hostSync = SyncEngine(hostTransport, scope, isHost = { true })
        val servicePeer = MutableStateFlow<String?>(null)
        ConnectionObserver(
            scope,
            guestManager,
            guestChat,
            guestSync,
            startService = { servicePeer.value = it.name },
            stopService = { servicePeer.value = null },
        ).start()

        hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
        val payload = withTimeout(5_000) {
            while (hostManager.pairing.value == null) delay(20)
            hostManager.pairing.value!!
        }
        signingDomain = dev.trainchat.crypto.RoomId.signingIdOfPsk(payload.psk())

        // Старая попытка: TCP уже открыт, но INIT задержан в GatedLink.
        guestManager.joinAt(payload, "127.0.0.1")
        val gated = withTimeout(5_000) {
            while (gatedRef.get() == null ||
                guestManager.status.value != ConnectionStatus.Handshaking
            ) {
                delay(20)
            }
            gatedRef.get()!!
        }

        // Новое подключение поверх старого: reset() отменяет старую задачу,
        // но та заблокирована в send() и ещё не дошла до finally.
        guestManager.joinAt(payload, "127.0.0.1")
        withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
        withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }
        withTimeout(5_000) { guestManager.participants.first { it.isNotEmpty() } }
        assertNotNull(guestManager.peer.value)
        withTimeout(5_000) { servicePeer.first { it == ConnectionStatus.Connected.name } }

        // Отпускаем старый handshake: его finally отработает поверх новой сессии.
        gate.countDown()
        withTimeout(5_000) { gated.closed.await() }
        delay(100)

        assertEquals(ConnectionStatus.Connected, guestManager.status.value)
        assertNotNull(
            "старая попытка не должна обнулять собеседника",
            guestManager.peer.value,
        )
        assertTrue(
            "старая попытка не должна снимать новую сессию с транспорта",
            guestManager.participants.value.isNotEmpty(),
        )
        assertEquals(ConnectionStatus.Connected.name, servicePeer.value)
        hostSync.publish(positionMs = 12_345, playing = false)
        val anchor = withTimeout(5_000) { guestSync.remoteAnchor.first { it != null } }
        assertEquals(12_345L, anchor?.positionMs)
        hostChat.send("текущая сессия")
        val messages = withTimeout(5_000) {
            guestChat.messages.first { list -> list.any { it.text == "текущая сессия" } }
        }
        assertEquals("host-id", messages.first { it.text == "текущая сессия" }.senderId)
    }

    /** Канал без трафика: нужен только как объект для «чужой» попытки. */
    private class EmptyFrameChannel : FrameChannel {
        override val incoming: Flow<ByteArray> = emptyFlow()

        override suspend fun send(payload: ByteArray) = Unit
    }

    // Единый бюджет ожидания для сокетных барьеров этого сценария
    // (раньше — россыпь withTimeout 5/5/10/5 с на каждую стадию).
    private suspend fun <T> await(timeoutMs: Long = 10_000, block: suspend () -> T): T = withTimeout(timeoutMs) { block() }

    @Test
    fun `closing a stale established attempt keeps the live session`() = runBlocking {
        staleCloseScenario(closeStaleBeforeJoin = false)
    }

    @Test
    fun `closing a stale established attempt before join does not block the new session`() = runBlocking {
        staleCloseScenario(closeStaleBeforeJoin = true)
    }

    /**
     * Закрытие уже не текущей, но «установленной» попытки не должно
     * обнулять живую сессию гостя и снимать её с транспорта — ни после
     * подключения ([closeStaleBeforeJoin] = false), ни до него (true).
     * Порядок событий фиксируем барьерами по StateFlow, а не слипами:
     * сначала дожидаемся полностью активной сессии с обеих сторон и
     * снимка peer/participants, закрываем stale-пару и ждём её реальных
     * состояний Closed, затем проверяем снимок и обмен сообщением
     * по живой сессии.
     */
    private suspend fun staleCloseScenario(closeStaleBeforeJoin: Boolean) {
        val hostTransport = SwitchableTransport(scope)
        val guestTransport = SwitchableTransport(scope)
        val hostManager = ConnectionManager(
            context,
            scope,
            "host-pc",
            hostTransport,
            localDeviceId = "host-id",
            openLink = ::loopbackLink,
        )
        val guestManager = ConnectionManager(
            context,
            scope,
            "guest-pc",
            guestTransport,
            localDeviceId = "guest-id",
            openLink = ::loopbackLink,
        )
        host = hostManager
        guest = guestManager
        var signingDomain = ""
        val hostChat = dev.trainchat.chat.ChatRepository(
            hostTransport,
            scope,
            localId = "host-id",
            localName = "Host",
            signingRoomId = { signingDomain },
        )
        val guestChat = dev.trainchat.chat.ChatRepository(
            guestTransport,
            scope,
            localId = "guest-id",
            localName = "Guest",
            signingRoomId = { signingDomain },
        )
        hostChat.start()
        guestChat.start()

        var staleChannel: SecureChannel? = null
        var staleSession: MessageSession? = null
        try {
            hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
            // pairing публикуется после bind сокета (см. startHosting),
            // поэтому это настоящий барьер готовности, а не гонка с ним.
            val payload = await { hostManager.pairing.first { it != null } }!!
            signingDomain = dev.trainchat.crypto.RoomId.signingIdOfPsk(payload.psk())

            staleChannel = SecureChannel(
                raw = EmptyFrameChannel(),
                psk = ByteArray(32) { 1 },
                role = Role.GUEST,
                scope = scope,
            )
            staleSession = MessageSession(
                channel = staleChannel,
                local = DeviceInfo(role = Role.GUEST, name = "old"),
                scope = scope,
            )
            suspend fun closeStaleAndWait() {
                val session = staleSession!!
                val channel = staleChannel!!
                guestManager.closeEstablished(ConnectionManager.Established(session, channel))
                // Асинхронный launch внутри closeEstablished обязан
                // отработать; ждём именно Closed, а не фиксированные 100 мс.
                await { session.state.first { it == MessageSessionState.Closed } }
                await { channel.state.first { it == SecureChannelState.Closed } }
            }

            if (closeStaleBeforeJoin) {
                closeStaleAndWait()
            }

            guestManager.joinAt(payload, "127.0.0.1")
            await { guestManager.status.first { it == ConnectionStatus.Connected } }
            await { guestManager.peer.first { it != null } }
            await { guestManager.participants.first { it.isNotEmpty() } }
            await { hostManager.status.first { it == ConnectionStatus.Connected } }

            val livePeerId = guestManager.peer.value?.id
            assertNotNull("живой собеседник установлен до stale-close", livePeerId)
            val liveParticipants = guestManager.participants.value

            if (!closeStaleBeforeJoin) {
                closeStaleAndWait()
            }

            assertEquals(ConnectionStatus.Connected, guestManager.status.value)
            assertEquals(
                "живой собеседник не должен меняться от stale-close",
                livePeerId,
                guestManager.peer.value?.id,
            )
            assertEquals(
                "живая сессия не должна сниматься с транспорта",
                liveParticipants,
                guestManager.participants.value,
            )

            // Обмен по новой (живой) сессии после stale-close.
            hostChat.switchRoom("room-1")
            guestChat.switchRoom("room-1")
            val marker = "привет после закрытия старой попытки"
            guestChat.send(marker)
            await {
                hostChat.messages.first { list -> list.any { it.text == marker } }
            }
        } finally {
            // Уборка обязана дойти до конца, даже если тело упало по
            // таймауту теста: NonCancellable + без исключений наружу.
            withContext(NonCancellable) {
                runCatching { staleSession?.close() }
                runCatching { staleChannel?.close() }
                runCatching { guestManager.disconnect() }
                runCatching { hostManager.disconnect() }
            }
        }
    }

    @Test
    fun `host stays open while second guest handshake is in progress`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guest1 = ConnectionManager(
                context,
                scope,
                "guest-one",
                SwitchableTransport(scope),
                localDeviceId = "guest-one-id",
                openLink = ::loopbackLink,
            )
            val guest2 = ConnectionManager(
                context,
                scope,
                "guest-two",
                SwitchableTransport(scope),
                localDeviceId = "guest-two-id",
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guest1
            extraManagers += guest1
            extraManagers += guest2

            hostManager.startLoopback(restore = restorePayload("Host"), bindHost = "127.0.0.1")
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(10_000) {
                while (hostManager.pairing.value == null) delay(20)
                hostManager.pairing.value!!
            }

            guest1.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { guest1.status.first { it == ConnectionStatus.Connected } }
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Connected } }

            // Второй гость виснет в подтверждении, пока первый уходит.
            // Хост уже Connected (участников двое), поэтому в WaitingApproval
            // он не переходит — ждём именно joinRequest.
            guest = guest2
            guest2.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) {
                hostManager.joinRequest.first { it != null }
            }

            // Первый (подключённый) гость явно закрывает комнату:
            // пока идёт handshake второго, хост не должен падать в Idle.
            guest1.closeRoom()

            // Дожидаемся, что closeRoom реально отработал (гость ушёл в Idle —
            // значит, Bye ушёл и хост его обработал), а не спим вслепую.
            withTimeout(10_000) { guest1.status.first { it == ConnectionStatus.Idle } }
            // Handshake второго всё ещё жив: хост ждёт решения пользователя.
            assertNotNull(hostManager.joinRequest.value)
            val hostStatus = hostManager.status.value
            assertTrue(
                "хост не закрывает комнату, пока идёт handshake второго гостя, статус=$hostStatus",
                hostStatus == ConnectionStatus.Connected ||
                    hostStatus == ConnectionStatus.Hosting ||
                    hostStatus == ConnectionStatus.WaitingApproval,
            )
        }
    }

    @Test
    fun `waiting guest does not connect after host closes room`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
                openLink = ::loopbackLink,
            )
            val guest1 = ConnectionManager(
                context,
                scope,
                "guest-one",
                SwitchableTransport(scope),
                localDeviceId = "guest-one-id",
                openLink = ::loopbackLink,
            )
            val guest2 = ConnectionManager(
                context,
                scope,
                "guest-two",
                SwitchableTransport(scope),
                localDeviceId = "guest-two-id",
                openLink = ::loopbackLink,
            )
            host = hostManager
            guest = guest1
            extraManagers += guest1
            extraManagers += guest2

            hostManager.startLoopback(restore = restorePayload("Host"), bindHost = "127.0.0.1")
            withTimeout(10_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(10_000) {
                while (hostManager.pairing.value == null) delay(20)
                hostManager.pairing.value!!
            }

            guest1.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) {
                hostManager.status.first { it == ConnectionStatus.WaitingApproval }
            }
            hostManager.approveJoin(true)
            withTimeout(10_000) { guest1.status.first { it == ConnectionStatus.Connected } }

            guest = guest2
            guest2.joinAt(payload, "127.0.0.1")
            withTimeout(10_000) {
                hostManager.joinRequest.first { it != null }
            }

            // Хост закрывает комнату, пока второй гость ждёт подтверждения:
            // второй гость не должен оказаться в Connected.
            hostManager.closeRoom()

            withTimeout(10_000) {
                guest2.status.first {
                    it == ConnectionStatus.RoomClosed ||
                        it == ConnectionStatus.Failed ||
                        it == ConnectionStatus.Reconnecting
                }
            }
            assertTrue(
                "ожидающий гость не подключился после закрытия комнаты",
                guest2.status.value != ConnectionStatus.Connected,
            )
        }
    }

    @Test
    fun `starting a new room right after closeRoom is not cancelled`() = runBlocking {
        val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope), openLink = ::loopbackLink)
        host = hostManager

        hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
        val first = withTimeout(5_000) {
            while (hostManager.pairing.value == null) delay(20)
            hostManager.pairing.value
        }
        assertNotNull(first)

        // Отложенный disconnect() из closeRoom не должен погасить комнату,
        // созданную сразу после закрытия.
        hostManager.closeRoom()
        hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")

        // Старое Hosting не считается: дожидаемся нового pairing и проверяем,
        // что комната жива и не ушла в Idle после отложенного disconnect.
        val second = withTimeout(5_000) {
            while (hostManager.pairing.value == null) delay(20)
            hostManager.pairing.value
        }
        assertNotNull(second)
        // psk генерируется заново на каждый startHosting — payload другой.
        assertNotEquals(first, second)
        delay(500)
        assertEquals(ConnectionStatus.Hosting, hostManager.status.value)
    }

    @Test
    fun `first signed chat after welcome crosses the room with its author`() = runBlocking {
        val hostTransport = SwitchableTransport(scope)
        val guestTransport = SwitchableTransport(scope)
        val hostManager = ConnectionManager(
            context,
            scope,
            "host-pc",
            hostTransport,
            localDeviceId = "host-id",
            openLink = ::loopbackLink,
        )
        val guestManager = ConnectionManager(
            context,
            scope,
            "guest-pc",
            guestTransport,
            localDeviceId = "guest-id",
            openLink = ::loopbackLink,
        )
        host = hostManager
        guest = guestManager
        var signingDomain = ""
        val hostChat = dev.trainchat.chat.ChatRepository(
            hostTransport,
            scope,
            localId = "host-id",
            localName = "Host",
            signingRoomId = { signingDomain },
        )
        val guestChat = dev.trainchat.chat.ChatRepository(
            guestTransport,
            scope,
            localId = "guest-id",
            localName = "Guest",
            signingRoomId = { signingDomain },
        )
        hostChat.start()
        guestChat.start()
        hostChat.switchRoom("room-1")
        guestChat.switchRoom("room-1")

        hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
        val payload = withTimeout(5_000) {
            while (hostManager.pairing.value == null) delay(20)
            hostManager.pairing.value!!
        }
        signingDomain = dev.trainchat.crypto.RoomId.signingIdOfPsk(payload.psk())
        guestManager.joinAt(payload, "127.0.0.1")
        withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }

        guestChat.send("привет")

        val received = withTimeout(10_000) {
            hostChat.messages.first { list -> list.any { it.text == "привет" } }
        }.first { it.text == "привет" }
        assertEquals("автор определяется ключом, а не подставленным id", "guest-id", received.senderId)
    }

    @Test
    fun `unsigned chat from a signed peer is dropped`() = runBlocking {
        val hostTransport = SwitchableTransport(scope)
        val guestTransport = SwitchableTransport(scope)
        val hostManager = ConnectionManager(
            context,
            scope,
            "host-pc",
            hostTransport,
            localDeviceId = "host-id",
            openLink = ::loopbackLink,
        )
        val guestManager = ConnectionManager(
            context,
            scope,
            "guest-pc",
            guestTransport,
            localDeviceId = "guest-id",
            openLink = ::loopbackLink,
        )
        host = hostManager
        guest = guestManager
        val hostChat = dev.trainchat.chat.ChatRepository(
            hostTransport,
            scope,
            localId = "host-id",
            localName = "Host",
        )
        hostChat.start()

        hostManager.startLoopback(port = 0, bindHost = "127.0.0.1")
        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Hosting } }
        val payload = withTimeout(5_000) {
            while (hostManager.pairing.value == null) delay(20)
            hostManager.pairing.value!!
        }
        guestManager.joinAt(payload, "127.0.0.1")
        withTimeout(10_000) { guestManager.status.first { it == ConnectionStatus.Connected } }
        hostChat.switchRoom("room-1")

        // v4-гость обязан подписывать: без подписи сообщение не принимается,
        // даже если senderId выглядит как id хоста.
        guestTransport.send(
            dev.trainchat.proto.ChatMessageWire(
                id = "spoof",
                text = "я хост",
                sentAtMillis = 1L,
                senderId = "host-id",
            ),
        )
        delay(1_000)

        assertTrue(
            "неподписанное сообщение v4-пира не должно попасть в чат",
            hostChat.messages.value.none { it.text == "я хост" },
        )
    }
}
