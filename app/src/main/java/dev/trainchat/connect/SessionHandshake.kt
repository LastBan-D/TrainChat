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
import kotlin.coroutines.ContinuationInterceptor
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Таймаут Hello: ретраится как IOException, на карточке показывается локализованно. */
internal class ProtocolHandshakeTimeoutException(cause: Throwable) : IOException("protocol handshake timeout", cause)

/** Устанавливает защищённый канал и проверяет Hello до решений о допуске в комнату. */
internal class SessionHandshake(private val scope: CoroutineScope, private val identity: DeviceIdentity) {
    private val workDispatcher: CoroutineDispatcher =
        (scope.coroutineContext[ContinuationInterceptor] as? CoroutineDispatcher)
            ?.takeUnless { it is MainCoroutineDispatcher }
            ?: Dispatchers.IO

    suspend fun open(
        channel: SecureChannel,
        link: Link,
        psk: ByteArray,
        pinnedPeerSigningKey: String? = null,
        localDevice: suspend () -> DeviceInfo,
    ): MessageSession {
        openChannel(channel)
        // После защищённого рукопожатия живость проверяет протокол.
        (link as? TcpLink)?.setReadTimeout(0)
        val session = MessageSession(
            channel = channel,
            local = withContext(workDispatcher) { localDevice() },
            scope = scope,
            identity = identity,
            roomId = RoomId.signingIdOfPsk(psk),
            channelBinding = channel.channelBinding(),
            pinnedPeerSigningKey = pinnedPeerSigningKey,
            legacyRoomId = RoomId.ofPsk(psk),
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

    @Suppress("ThrowsCount")
    internal suspend fun awaitHello(session: MessageSession) {
        val ready = try {
            withTimeout(10.seconds) {
                // StateFlow can skip Ready when the host immediately sends Bye.
                session.state.first {
                    it == MessageSessionState.Ready || it == MessageSessionState.Failed || it == MessageSessionState.Closed
                }
            }
        } catch (timeout: TimeoutCancellationException) {
            throw ProtocolHandshakeTimeoutException(timeout)
        }
        if (ready == MessageSessionState.Closed) {
            session.peerClosed.value?.let { throw PeerClosedException(it) }
            throw ProtocolHandshakeTimeoutException(IOException("connection closed during Hello"))
        }
        if (ready != MessageSessionState.Ready) {
            // A slow Hello or a peer that closed the socket before Hello is a
            // transient network condition, not a protocol rejection: let the
            // connector retry instead of failing the room permanently.
            if (session.failureReason == "handshake timeout" || session.isTransientHandshakeFailure) {
                throw ProtocolHandshakeTimeoutException(
                    IOException(session.failureReason ?: "protocol handshake timeout"),
                )
            }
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
