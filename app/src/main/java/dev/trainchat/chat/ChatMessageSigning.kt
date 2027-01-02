package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.MessageSigner
import dev.trainchat.diag.TransferProbe
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.MediaUpdate
import dev.trainchat.proto.Message
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class ChatMessageSigning(
    private val identity: DeviceIdentity,
    private val signingDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val roomId: () -> String,
) {
    suspend fun sign(message: ChatMessageWire, forRoom: String? = null): ChatMessageWire = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom ?: roomId(), message) },
        )
    }

    suspend fun sign(message: ChatEdit, forRoom: String? = null): ChatEdit = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom ?: roomId(), message) },
        )
    }

    suspend fun sign(message: ChatDelete, forRoom: String? = null): ChatDelete = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom ?: roomId(), message) },
        )
    }

    suspend fun sign(message: Reaction, forRoom: String? = null): Reaction = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom ?: roomId(), message) },
        )
    }

    suspend fun sign(message: ChatImageChunk, forRoom: String? = null): ChatImageChunk = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom ?: roomId(), message) },
        )
    }

    suspend fun sign(message: ChatAck, forRoom: String = roomId()): ChatAck = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom, message) },
        )
    }

    suspend fun sign(message: PlaybackCommand): PlaybackCommand = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(roomId(), message) },
        )
    }

    suspend fun sign(message: MediaUpdate, forRoom: String? = null): MediaUpdate = withContext(signingDispatcher) {
        message.copy(
            senderKey = identity.publicKeyBase64(),
            signature = signPayload { canonicalPayload(forRoom ?: roomId(), message) },
        )
    }

    private inline fun signPayload(payload: () -> ByteArray): String {
        val started = TransferProbe.begin()
        val bytes = payload()
        return identity.sign(bytes).also { TransferProbe.end(TransferProbe.Phase.SIGN, bytes.size, started) }
    }

    /**
     * Переподписывает исходящее сообщение локального автора под конкретный
     * домен пира (legacy 2.4.0/2.4.1). Возвращает null, если сообщение уже
     * подписано дефолтным доменом, не является подписываемым или принадлежит
     * другому автору (ретрансляция чужих кадров не переподписывается).
     */
    suspend fun resign(message: Message, targetDomain: String): Message? = withContext(signingDispatcher) {
        val defaultDomain = roomId()
        val domain = targetDomain.ifBlank { defaultDomain }
        if (domain == defaultDomain) return@withContext null
        val localKey = identity.publicKeyBase64()
        when (message) {
            is ChatMessageWire -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is ChatEdit -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is ChatDelete -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is Reaction -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is ChatImageChunk -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is ChatAck -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is PlaybackCommand -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            is MediaUpdate -> if (message.senderKey == localKey) {
                message.copy(signature = signPayload { canonicalPayload(domain, message) })
            } else {
                null
            }
            else -> null
        }
    }
}

internal fun canonicalPayload(roomId: String, message: ChatMessageWire): ByteArray = MessageSigner.chatPayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    id = message.id,
    sentAtMillis = message.sentAtMillis,
    replyTo = message.replyTo,
    text = message.text,
    imageBase64 = message.imageBase64,
    imageChunks = message.imageChunks,
)

internal fun canonicalPayload(roomId: String, message: ChatEdit): ByteArray = MessageSigner.editPayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    id = message.id,
    text = message.text,
)

internal fun canonicalPayload(roomId: String, message: ChatDelete): ByteArray = MessageSigner.deletePayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    id = message.id,
)

internal fun canonicalPayload(roomId: String, message: Reaction): ByteArray = MessageSigner.reactionPayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    messageId = message.messageId,
    emoji = message.emoji,
)

internal fun canonicalPayload(roomId: String, message: ChatImageChunk): ByteArray = MessageSigner.chunkPayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    messageId = message.messageId,
    index = message.index,
    total = message.total,
    data = message.data,
)

internal fun canonicalPayload(roomId: String, message: ChatAck): ByteArray = MessageSigner.ackPayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    id = message.id,
    read = message.read,
    to = message.to.orEmpty(),
)

internal fun canonicalPayload(roomId: String, message: PlaybackCommand): ByteArray = MessageSigner.playbackCommandPayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    action = message.action.name,
    positionMs = message.positionMs,
)

internal fun canonicalPayload(roomId: String, message: MediaUpdate): ByteArray = MessageSigner.mediaUpdatePayload(
    roomId = roomId,
    senderId = message.senderId.orEmpty(),
    name = message.media?.name,
    sizeBytes = message.media?.sizeBytes,
    durationMs = message.media?.durationMs,
    sha256 = message.media?.sha256,
    requestAnchor = message.requestAnchor,
)
