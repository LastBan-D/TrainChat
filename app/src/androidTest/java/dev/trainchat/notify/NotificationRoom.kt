package dev.trainchat.notify

import dev.trainchat.di.appGraph
import dev.trainchat.net.RoomListener
import dev.trainchat.transport.Link
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow

/** In-process peers keep notification tests independent of emulator BLE hardware. */
internal class NotificationRoom : RoomListener {
    private val pending = Channel<Link>(1)

    fun host() = appGraph.connection.startRoom(null) { this }

    suspend fun guest(): Link {
        val toGuest = Channel<ByteArray>(4)
        val toHost = Channel<ByteArray>(4)
        pending.send(Endpoint(toHost, toGuest))
        return Endpoint(toGuest, toHost)
    }

    override suspend fun start(room: String) = Unit
    override suspend fun accept() = pending.receive()
    override fun address(link: Link) = "fixture"
    override fun close() {
        pending.close()
    }

    private class Endpoint(
        private val inbox: Channel<ByteArray>,
        private val outbox: Channel<ByteArray>,
    ) : Link {
        override val incoming = inbox.receiveAsFlow()
        override suspend fun send(payload: ByteArray) = outbox.send(payload.copyOf())
        override suspend fun close() {
            inbox.close()
            outbox.close()
        }
    }
}
