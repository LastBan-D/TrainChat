package dev.trainchat.chat

import dev.trainchat.crypto.MessageSigner
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.Message
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction
import java.util.concurrent.ConcurrentHashMap

/** Signature validation for host-authenticated guests and host-relayed messages. */
internal class SignedMessageVerifier {
    private val pinnedKeys = ConcurrentHashMap<String, String>()

    fun clearSession() = pinnedKeys.clear()

    fun verifyFromPeer(peer: TransportPeer, message: Message, roomId: String): Boolean {
        val signed = signedFields(message, roomId) ?: return false
        if (signed.signature.isNullOrBlank() || peer.info.signingKey.isBlank()) return false
        if (signed.senderId != peer.info.id || signed.senderKey != peer.info.signingKey) return false
        return MessageSigner.verify(peer.info.signingKey, signed.payload, signed.signature)
    }

    @Suppress("ReturnCount")
    fun verifyFromHost(
        message: Message,
        roomId: String,
        host: DeviceInfo?,
        fallbackRoomId: String? = null,
    ): Message? {
        val signed = signedFields(message, roomId)
            ?: return if (message is PlaybackCommand) null else message
        if (signed.signature.isNullOrBlank()) return null
        val id = signed.senderId.orEmpty()
        val key = signed.senderKey.orEmpty()
        if (id.isBlank() || key.isBlank()) return null
        var valid = MessageSigner.verify(key, signed.payload, signed.signature)
        if (!valid && fallbackRoomId != null && id != host?.id) {
            // В смешанной комнате ретранслированный гость мог подписать кадр
            // своим legacy-доменом (compat 2.4.1). Медиа/команды хоста так
            // не принимаются: для host.id действует только его домен.
            val alternate = signedFields(message, fallbackRoomId) ?: return null
            valid = MessageSigner.verify(key, alternate.payload, alternate.signature)
        }
        if (!valid) return null
        if (host != null && id == host.id && key != host.signingKey) return null
        val pinned = pinnedKeys.putIfAbsent(id, key)
        if (pinned != null && pinned != key) return null
        return message
    }

    private fun signedFields(message: Message, roomId: String): SignedFields? = when (message) {
        is ChatMessageWire -> SignedFields(
            message.senderId,
            message.senderKey,
            message.signature,
            canonicalPayload(roomId, message),
        )
        is ChatEdit -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        is ChatDelete -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        is Reaction -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        is ChatImageChunk -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        is ChatAck -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        is PlaybackCommand -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        is MediaUpdate -> SignedFields(message.senderId, message.senderKey, message.signature, canonicalPayload(roomId, message))
        else -> null
    }

    private data class SignedFields(
        val senderId: String?,
        val senderKey: String?,
        val signature: String?,
        val payload: ByteArray,
    )
}
