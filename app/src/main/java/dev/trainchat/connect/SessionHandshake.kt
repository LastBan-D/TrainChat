package dev.trainchat.connect

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.RoomId
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelException
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.net.TcpLink
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.transport.Link
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Устанавливает защищённый канал и проверяет Hello до решений о допуске в комнату. */
internal class SessionHandshake(private val scope: CoroutineScope, private val identity: DeviceIdentity) {
    suspend fun open(
        channel: SecureChannel,
        link: Link,
        psk: ByteArray,
        pinnedPeerSigningKey: String? = null,
        localDevice: () -> DeviceInfo,
    ): MessageSession {
        openChannel(channel)
        // После защищённого рукопожатия живость проверяет протокол.
        (link as? TcpLink)?.setReadTimeout(0)
        val session = MessageSession(
            channel = channel,
            local = localDevice(),
            scope = scope,
            identity = identity,
            roomId = RoomId.ofPsk(psk),
            channelBinding = channel.channelBinding(),
            pinnedPeerSigningKey = pinnedPeerSigningKey,
        )
        session.start()
        awaitHello(session)
        return session
    }

    private suspend fun openChannel(channel: SecureChannel) {
        try {
            channel.handshake()
        } catch (error: SecureChannelException) {
            throw if (isTransient(error)) {
                error
            } else {
                ConnectionRejectedException("Не удалось установить защищённое соединение. Проверьте QR-код.", error)
            }
        }
        if (channel.state.value != SecureChannelState.Ready) {
            throw ConnectionRejectedException("Шифрованный канал не готов")
        }
    }

    private suspend fun awaitHello(session: MessageSession) {
        val ready = try {
            withTimeout(10.seconds) {
                session.state.first { it == MessageSessionState.Ready || it == MessageSessionState.Failed }
            }
        } catch (timeout: TimeoutCancellationException) {
            throw IOException("Истекло время рукопожатия протокола", timeout)
        }
        if (ready != MessageSessionState.Ready) {
            throw ConnectionRejectedException("Несовместимая версия протокола или отказ собеседника")
        }
    }

    private fun isTransient(error: Throwable): Boolean {
        var current: Throwable? = error
        while (current != null) {
            when (current) {
                is IOException,
                is NoSuchElementException,
                is ClosedReceiveChannelException,
                is TimeoutCancellationException,
                -> return true
            }
            current = current.cause
        }
        return false
    }
}
