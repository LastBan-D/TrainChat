package dev.trainchat.connect

import android.Manifest
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.LocalAddresses
import dev.trainchat.net.TcpServer
import dev.trainchat.net.WifiHotspotController
import dev.trainchat.net.WifiSetupException
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import java.util.Collections
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Early HostServer failure branches that do not open listening sockets. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [dev.trainchat.net.WifiBranchCoverageTest.ScriptedWifiManager::class])
class HostServerBranchCoverageTest {
    private val context: ContextWrapper get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        shadowOf(context).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        dev.trainchat.net.WifiBranchCoverageTest.ScriptedWifiManager.behavior = {}
    }

    @After
    fun tearDown() {
        dev.trainchat.net.WifiBranchCoverageTest.ScriptedWifiManager.behavior = {}
    }

    private fun server(hotspot: WifiHotspotController = WifiHotspotController(context)) = HostServer(
        scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
        deviceName = "Host",
        hotspot = hotspot,
        localAddressEntries = { listOf(LocalAddresses.Entry("wlan0", "192.168.1.10", 24)) },
        backoff = BackoffPolicy(),
        peerJobs = Collections.synchronizedSet(mutableSetOf<Job>()),
        preAuthLimiter = PreAuthLimiter(),
        signingKey = { "signing-key" },
        wifiInterfaceNames = { emptySet() },
    )

    @Test
    fun `hotspot permission failure reports error and skips addresses and server`() = runTest {
        shadowOf(context).denyPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val lifecycle = StubLifecycle()
        server().run(
            createHotspot = true,
            restore = null,
            port = 0,
            bindHost = "127.0.0.1",
            lifecycle = lifecycle,
        )

        assertEquals(listOf(ConnectionStatus.StartingHotspot), lifecycle.statuses)
        val failure = lifecycle.failures.single()
        assertTrue(failure is WifiSetupException)
        assertEquals(dev.trainchat.net.WifiErrorKind.PERMISSION, (failure as WifiSetupException).kind)
        assertTrue(lifecycle.addresses.isEmpty())
        assertTrue(lifecycle.servers.isEmpty())
        assertTrue(lifecycle.rooms.isEmpty())
    }

    @Test
    fun `hotspot creation timeout reports timeout error without binding server`() = runTest {
        val lifecycle = StubLifecycle()
        val job = launch {
            server().run(
                createHotspot = true,
                restore = null,
                port = 0,
                bindHost = "127.0.0.1",
                lifecycle = lifecycle,
            )
        }
        runCurrent()
        assertTrue("hotspot start must suspend before timeout", lifecycle.failures.isEmpty())
        advanceTimeBy(15_001)
        runCurrent()
        job.join()

        assertEquals(listOf(ConnectionStatus.StartingHotspot), lifecycle.statuses)
        val failure = lifecycle.failures.single()
        assertTrue(failure is WifiSetupException)
        assertEquals("Таймаут создания точки доступа", failure.message)
        assertTrue(lifecycle.addresses.isEmpty())
        assertTrue(lifecycle.servers.isEmpty())
    }

    @Test
    fun `missing room interface fails only while hosting attempt is current`() = runTest {
        val current = StubLifecycle(current = true)
        val stale = StubLifecycle(current = false)
        val noAddresses = HostServer(
            scope = this,
            deviceName = "Host",
            hotspot = WifiHotspotController(context),
            localAddressEntries = { emptyList() },
            backoff = BackoffPolicy(),
            peerJobs = Collections.synchronizedSet(mutableSetOf()),
            preAuthLimiter = PreAuthLimiter(),
            signingKey = { "key" },
            wifiInterfaceNames = { emptySet() },
        )

        noAddresses.run(createHotspot = false, restore = null, port = 0, bindHost = null, lifecycle = current)
        noAddresses.run(createHotspot = false, restore = null, port = 0, bindHost = null, lifecycle = stale)

        assertEquals(listOf(ConnectionStatus.Hosting), current.statuses)
        assertEquals(listOf(listOf<String>()), current.addresses)
        val failure = current.failures.single()
        assertTrue(failure is WifiSetupException)
        assertEquals("Не найден интерфейс локальной сети для комнаты", failure.message)
        assertTrue(current.servers.isEmpty())
        assertTrue(stale.failures.isEmpty())
        assertTrue(stale.servers.isEmpty())
    }

    @Test
    fun `retired host cannot publish a room after delayed key lookup`() = kotlinx.coroutines.runBlocking {
        val lifecycle = StubLifecycle()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val gate = java.util.concurrent.CountDownLatch(1)
        val server = HostServer(
            scope = this,
            deviceName = "Host",
            hotspot = WifiHotspotController(context),
            localAddressEntries = { emptyList() },
            backoff = BackoffPolicy(),
            peerJobs = Collections.synchronizedSet(mutableSetOf<Job>()),
            preAuthLimiter = PreAuthLimiter(),
            signingKey = {
                entered.complete(Unit)
                check(gate.await(5, java.util.concurrent.TimeUnit.SECONDS))
                "key"
            },
            wifiInterfaceNames = { emptySet() },
        )
        val attempt = launch { server.run(false, null, 0, "127.0.0.1", lifecycle) }
        kotlinx.coroutines.withTimeout(5_000) { entered.await() }
        lifecycle.current = false
        lifecycle.servers.single().close()
        gate.countDown()
        kotlinx.coroutines.withTimeout(5_000) { attempt.join() }
        assertTrue(lifecycle.rooms.isEmpty())
        assertEquals(listOf(ConnectionStatus.Hosting), lifecycle.statuses)
    }

    @Test
    fun `retired server closes its discovery child after accept exits`() = kotlinx.coroutines.runBlocking {
        val lifecycle = StubLifecycle()
        val attempt = launch { server().run(false, null, 0, "127.0.0.1", lifecycle) }
        kotlinx.coroutines.withTimeout(5_000) {
            while (lifecycle.rooms.isEmpty()) kotlinx.coroutines.delay(10)
        }
        lifecycle.current = false
        lifecycle.servers.single().close()
        kotlinx.coroutines.withTimeout(5_000) { attempt.join() }
        assertTrue(attempt.children.none())
        assertEquals(1, lifecycle.rooms.size)
    }

    private class StubLifecycle(var current: Boolean = true) : HostServer.Lifecycle {
        val statuses = mutableListOf<ConnectionStatus>()
        val addresses = mutableListOf<List<String>>()
        val servers = mutableListOf<TcpServer>()
        val rooms = mutableListOf<PairingPayload>()
        val failures = mutableListOf<Throwable>()

        override fun isCurrent(): Boolean = current
        override fun status(status: ConnectionStatus) {
            statuses += status
        }

        override fun addresses(addresses: List<String>) {
            this.addresses += addresses
        }

        override fun server(server: TcpServer) {
            servers += server
        }

        override fun room(payload: PairingPayload) {
            rooms += payload
        }

        override fun fail(error: Throwable) {
            failures += error
        }

        override suspend fun onPeer(link: Link, psk: ByteArray, onHandshakeFinished: () -> Unit) = Unit
    }
}
