package dev.trainchat.net

import dev.trainchat.diag.DiagnosticsLog
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Привязка слушающего сокета к адресу комнаты и мягкий fallback. */
class TcpServerTest {

    @Before
    fun setUp() {
        DiagnosticsLog.clear()
    }

    @After
    fun tearDown() {
        DiagnosticsLog.clear()
    }

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    @Test
    fun `server binds to the requested room address`() {
        runBlocking {
            val port = freePort()
            val server = TcpServer(port, bindAddress = "127.0.0.1")
            server.start()
            try {
                val client = Socket("127.0.0.1", port)
                val link = withTimeout(5_000) { server.accept() }
                assertNotNull("гость принят на адресе комнаты", link)
                client.close()
                runCatching { link.close() }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `missing room address falls back to all interfaces`() {
        runBlocking {
            // TEST-NET-1 не назначен локально: bind должен упасть и уйти в fallback.
            val port = freePort()
            val server = TcpServer(port, bindAddress = "192.0.2.123")
            server.start()
            try {
                val client = Socket("127.0.0.1", port)
                val link = withTimeout(5_000) { server.accept() }
                assertNotNull("после fallback сервер доступен", link)
                assertTrue(DiagnosticsLog.asText().contains("слушаем все интерфейсы"))
                client.close()
                runCatching { link.close() }
            } finally {
                server.close()
            }
        }
    }
}
