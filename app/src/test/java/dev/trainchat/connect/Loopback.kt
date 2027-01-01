package dev.trainchat.connect

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.net.RoomListener
import dev.trainchat.net.TcpClient
import dev.trainchat.net.TcpLink
import dev.trainchat.net.TcpServer
import dev.trainchat.transport.Link

internal suspend fun loopbackLink(payload: PairingPayload): Link = TcpClient.connect("127.0.0.1", payload.port)

internal fun ConnectionManager.startLoopback(
    restore: PairingPayload? = null,
    port: Int = restore?.port ?: 0,
    bindHost: String = "127.0.0.1",
) {
    val server = TcpServer(port, bindHost)
    newListener = {
        object : RoomListener {
            override val port: Int get() = server.localPort
            override suspend fun start(room: String) = server.start()
            override suspend fun accept() = server.accept()
            override fun address(link: Link) = (link as TcpLink).remoteIp
            override fun close() = server.close()
        }
    }
    startHosting(restore)
}
