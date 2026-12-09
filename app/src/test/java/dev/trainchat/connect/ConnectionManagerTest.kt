package dev.trainchat.connect

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.SwitchableTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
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
class ConnectionManagerTest {

    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private var host: ConnectionManager? = null
    private var guest: ConnectionManager? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }

    @After
    fun tearDown() {
        host?.disconnect()
        guest?.disconnect()
        scope.cancel()
    }

    @Test
    fun `host closeRoom delivers bye and stops guest reconnect`() {
        runBlocking {
        val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope))
        val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope))
        host = hostManager
        guest = guestManager

        hostManager.startHosting()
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
        assertEquals("Ведущий закрыл комнату", guestManager.error.value)

        withTimeout(5_000) { hostManager.status.first { it == ConnectionStatus.Idle } }
        }
    }

    @Test
    fun `guest closeRoom closes host room too`() {
        runBlocking {
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope))
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope))
            host = hostManager
            guest = guestManager

            hostManager.startHosting()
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
    fun `host approves guest before connected`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                requireApproval = true,
            )
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope))
            host = hostManager
            guest = guestManager

            hostManager.startHosting()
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
            )
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope))
            host = hostManager
            guest = guestManager

            hostManager.startHosting()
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
            assertEquals("Ведущий отклонил подключение", guestManager.error.value)
        }
    }

    @Test
    fun `wrong psk fails guest and host stays open`() {
        runBlocking {
            val hostManager = ConnectionManager(context, scope, "host-pc", SwitchableTransport(scope))
            val guestManager = ConnectionManager(context, scope, "guest-pc", SwitchableTransport(scope))
            host = hostManager
            guest = guestManager

            hostManager.startHosting()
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
    fun `approved guest reconnects without second approval`() {
        runBlocking {
            val hostManager = ConnectionManager(
                context,
                scope,
                "host-pc",
                SwitchableTransport(scope),
                localDeviceId = "host-id",
                requireApproval = true,
            )
            val guestManager = ConnectionManager(
                context,
                scope,
                "guest-pc",
                SwitchableTransport(scope),
                localDeviceId = "guest-id",
            )
            host = hostManager
            guest = guestManager

            hostManager.startHosting()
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
            )
            val firstGuest = ConnectionManager(
                context,
                scope,
                "guest-one",
                SwitchableTransport(scope),
                localDeviceId = "guest-one-id",
            )
            host = hostManager
            guest = firstGuest

            hostManager.startHosting()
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
}
