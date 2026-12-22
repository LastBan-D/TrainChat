package dev.trainchat.net

import dev.trainchat.transport.FrameCodec
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/** Поведение таймаутов чтения на канале поверх TCP. */
class TcpLinkTest {

    @Test
    fun `a read that times out after the handshake deadline is lifted keeps the link open`() = runBlocking {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            server.accept().use { peer ->
                val link = TcpLink(client)
                try {
                    link.setReadTimeout(2_000)
                    // Первый кадр заставляет reader начать следующее чтение уже
                    // с выставленным таймаутом рукопожатия.
                    peer.getOutputStream().write(FrameCodec.encode("warm".toByteArray()))
                    peer.getOutputStream().flush()
                    assertEquals("warm", String(withTimeout(5_000) { link.incoming.first() }))
                    delay(300)
                    // Дедлайн снимается, пока reader заблокирован в чтении,
                    // унаследовавшем старый таймаут.
                    link.setReadTimeout(0)
                    val late = async { withTimeout(10_000) { link.incoming.first() } }
                    delay(2_200)
                    peer.getOutputStream().write(FrameCodec.encode("late".toByteArray()))
                    peer.getOutputStream().flush()
                    assertEquals("late", String(late.await()))
                } finally {
                    link.close()
                }
            }
        }
    }
}
