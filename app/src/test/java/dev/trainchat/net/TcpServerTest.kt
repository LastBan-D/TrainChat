package dev.trainchat.net

import dev.trainchat.diag.DiagnosticsLog
import java.net.BindException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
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

    @Test
    fun `server binds to the requested room address`() {
        runBlocking {
            // Port 0: фактический номер читаем из уже открытого сервера —
            // без окна между probe-and-close и повторным bind.
            val server = TcpServer(0, bindAddress = "127.0.0.1")
            server.start()
            val port = server.localPort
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
    fun `busy room address fails closed`() {
        val host = "127.0.0.1"
        ServerSocket(0, 1, InetAddress.getByName(host)).use { occupied ->
            val server = TcpServer(occupied.localPort, bindAddress = host)
            try {
                assertThrows(BindException::class.java) { runBlocking { server.start() } }
                assertThrows(IllegalStateException::class.java) { runBlocking { server.accept() } }
            } finally {
                server.close()
            }
        }
    }
}
