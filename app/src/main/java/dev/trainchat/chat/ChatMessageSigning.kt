package dev.trainchat.chat

import dev.trainchat.crypto.DeviceIdentity
import dev.trainchat.crypto.MessageSigner
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.PlaybackCommand
import dev.trainchat.proto.Reaction

internal class ChatMessageSigning(private val identity: DeviceIdentity, private val roomId: () -> String) {
    fun sign(message: ChatMessageWire): ChatMessageWire = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )

    fun sign(message: ChatEdit): ChatEdit = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )

    fun sign(message: ChatDelete): ChatDelete = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )

    fun sign(message: Reaction): Reaction = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )

    fun sign(message: ChatImageChunk): ChatImageChunk = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )

    fun sign(message: ChatAck): ChatAck = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )

    fun sign(message: PlaybackCommand): PlaybackCommand = message.copy(
        senderKey = identity.publicKeyBase64(),
        signature = identity.sign(canonicalPayload(roomId(), message)),
    )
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
