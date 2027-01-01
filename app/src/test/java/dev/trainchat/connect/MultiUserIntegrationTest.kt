package dev.trainchat.connect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.proto.PlaybackAction
import dev.trainchat.sync.SyncEngine
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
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
 * Три участника на реальных TCP-сокетах: хост + два гостя.
 * Проверяет roster, ready, ретрансляцию чата и закрытие комнаты.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MultiUserIntegrationTest {

    @Rule
    @JvmField
    val testTimeout: Timeout = Timeout.seconds(120)

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private val managers = mutableListOf<ConnectionManager>()
    private val chats = mutableListOf<ChatRepository>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        managers.forEach { it.disconnect() }
        chats.forEach { it.close() }
        scope.cancel()
    }

    private fun manager(name: String, id: String, transport: SwitchableTransport): ConnectionManager {
        transport.configureLocal(id, name)
        return ConnectionManager(
            context = context,
            scope = scope,
            deviceName = name,
            transport = transport,
            localDeviceId = id,
            openLink = ::loopbackLink,
        ).also { managers += it }
    }

    private fun chat(transport: SwitchableTransport, id: String, name: String): ChatRepository {
        var counter = 0
        val signingDomain = dev.trainchat.crypto.RoomId.signingIdOfPsk(ByteArray(32) { 7 })
        return ChatRepository(
            transport = transport,
            scope = scope,
            clock = { System.currentTimeMillis() },
            newId = { "$id-${++counter}" },
            localId = id,
            localName = name,
            signingRoomId = { signingDomain },
        ).also {
            chats += it
            it.start()
        }
    }

    @Test
    fun `host and two guests exchange chat and ready state`() {
        runBlocking {
            val hostTransport = SwitchableTransport(scope)
            val guest1Transport = SwitchableTransport(scope)
            val guest2Transport = SwitchableTransport(scope)
            val host = manager("Host", "host-id", hostTransport)
            val guest1 = manager("Guest 1", "guest-1", guest1Transport)
            val guest2 = manager("Guest 2", "guest-2", guest2Transport)
            val hostChat = chat(hostTransport, "host-id", "Host")
            val guest1Chat = chat(guest1Transport, "guest-1", "Guest 1")
            val guest2Chat = chat(guest2Transport, "guest-2", "Guest 2")

            host.startLoopback(
                bindHost = "127.0.0.1",
                restore = PairingPayload(
                    port = 0,
                    pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
                    displayName = "Host",
                ),
            )
            withTimeout(20_000) { host.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(20_000) {
                while (host.pairing.value == null) delay(20)
                host.pairing.value!!
            }
            guest1.joinAt(payload, "127.0.0.1")
            withTimeout(20_000) { guest1.status.first { it == ConnectionStatus.Connected } }
            guest2.joinAt(payload, "127.0.0.1")
            withTimeout(20_000) { guest2.status.first { it == ConnectionStatus.Connected } }
            withTimeout(20_000) { host.status.first { it == ConnectionStatus.Connected } }
            withTimeout(20_000) { hostTransport.participants.first { it.size == 3 } }
            withTimeout(20_000) { guest2Transport.participants.first { it.size == 3 } }

            assertEquals(3, hostTransport.participants.value.size)
            assertNotNull(hostTransport.participants.value.firstOrNull { it.id == "guest-1" })

            guest1Chat.send("от гостя 1")
            withTimeout(20_000) {
                hostChat.messages.first { list -> list.any { it.text == "от гостя 1" } }
            }
            val relayed = withTimeout(20_000) {
                guest2Chat.messages.first { list -> list.any { it.text == "от гостя 1" } }
            }.first { it.text == "от гостя 1" }
            guest2Chat.react(relayed.id, "👍")
            withTimeout(20_000) {
                hostChat.messages.first { list ->
                    list.firstOrNull { it.id == relayed.id }?.reactions?.get("👍") == 1
                }
            }

            withTimeout(20_000) {
                hostChat.messages.first { list -> list.any { it.isSystem && it.text.contains("joined") } }
            }

            hostChat.send("от хоста")
            withTimeout(20_000) {
                guest1Chat.messages.first { list -> list.any { it.text == "от хоста" } }
            }
            withTimeout(20_000) {
                guest2Chat.messages.first { list -> list.any { it.text == "от хоста" } }
            }

            guest1.setLocalReady(true)
            withTimeout(20_000) {
                hostTransport.participants.first { list ->
                    list.firstOrNull { it.id == "guest-1" }?.ready == true
                }
            }
            withTimeout(20_000) {
                guest2Transport.participants.first { list ->
                    list.firstOrNull { it.id == "guest-1" }?.ready == true
                }
            }

            val signer = dev.trainchat.chat.ChatMessageSigning(
                dev.trainchat.crypto.SoftwareDeviceIdentity,
            ) { dev.trainchat.crypto.RoomId.signingIdOfPsk(ByteArray(32) { 7 }) }
            val hostSync = SyncEngine(hostTransport, scope, isHost = { true })
            val guestSync = SyncEngine(
                guest1Transport,
                scope,
                isHost = { false },
                localId = { "guest-1" },
                signCommand = { signer.sign(it) },
            )
            hostSync.start()
            guestSync.start()
            hostSync.publish(positionMs = 5_000, playing = true)
            withTimeout(20_000) {
                guestSync.remoteAnchor.first { it?.positionMs == 5_000L }
            }
            val command = async(start = CoroutineStart.UNDISPATCHED) { hostSync.commands.first() }
            guestSync.sendCommand(PlaybackAction.SEEK, 7_000)
            withTimeout(20_000) { command.await() }
            hostSync.stop()
            guestSync.stop()

            host.closeRoom()
            withTimeout(20_000) { guest1.status.first { it == ConnectionStatus.RoomClosed } }
            withTimeout(20_000) { guest2.status.first { it == ConnectionStatus.RoomClosed } }
            withTimeout(20_000) { hostTransport.participants.first { it.isEmpty() } }
        }
    }

    @Test
    fun `one of two guests leaves and host stays connected`() {
        runBlocking {
            val hostTransport = SwitchableTransport(scope)
            val guest1Transport = SwitchableTransport(scope)
            val guest2Transport = SwitchableTransport(scope)
            val host = manager("Host", "host-id", hostTransport)
            val guest1 = manager("Guest 1", "guest-1", guest1Transport)
            val guest2 = manager("Guest 2", "guest-2", guest2Transport)

            host.startLoopback(
                bindHost = "127.0.0.1",
                restore = PairingPayload(
                    port = 0,
                    pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 7 }),
                    displayName = "Host",
                ),
            )
            withTimeout(20_000) { host.status.first { it == ConnectionStatus.Hosting } }
            val payload = withTimeout(20_000) {
                while (host.pairing.value == null) delay(20)
                host.pairing.value!!
            }
            guest1.joinAt(payload, "127.0.0.1")
            withTimeout(20_000) { guest1.status.first { it == ConnectionStatus.Connected } }
            guest2.joinAt(payload, "127.0.0.1")
            withTimeout(20_000) { guest2.status.first { it == ConnectionStatus.Connected } }
            withTimeout(20_000) { host.status.first { it == ConnectionStatus.Connected } }
            withTimeout(20_000) { hostTransport.participants.first { it.size == 3 } }

            // Один из двух гостей явно отключается: комната у хоста и второго
            // гостя должна жить дальше, а не падать в Idle.
            guest1.closeRoom()

            withTimeout(20_000) { hostTransport.participants.first { it.size == 2 } }
            // Хост не уходит в Idle, пока остался второй гость.
            withTimeout(5_000) {
                while (host.status.value != ConnectionStatus.Connected &&
                    host.status.value != ConnectionStatus.Hosting
                ) {
                    delay(20)
                }
            }
            withTimeout(20_000) { guest2.status.first { it == ConnectionStatus.Connected } }
            assertTrue(
                "хост жив после ухода одного из двух гостей",
                host.status.value == ConnectionStatus.Connected ||
                    host.status.value == ConnectionStatus.Hosting,
            )
            assertEquals(
                ConnectionStatus.Connected,
                guest2.status.value,
            )
        }
    }
}
