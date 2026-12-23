package dev.trainchat.crypto

import java.io.ByteArrayOutputStream

/**
 * Канонические байты для подписи сообщений.
 *
 * Поля кодируются с длиной (4 байта BE), поэтому разделители внутри текста
 * или emoji не дают переставить/подменить поля. Подписываются ровно
 * неизменяемые сетевые поля; `senderId` входит в payload, чтобы отправитель
 * не мог выдать своё сообщение за чужое после ретрансляции.
 */
@Suppress("TooManyFunctions")
object MessageSigner {

    private const val TAG = "trainchat/sig/v1"

    fun helloPayload(
        roomId: String,
        deviceId: String,
        authToken: String,
        role: String,
        channelBinding: String = "",
    ): ByteArray = build(
        "hello",
        roomId,
        deviceId,
        authToken,
        role,
        channelBinding,
    )

    /**
     * V2 Hello payload (2.4.2+): тот же legacy-формат и те же поля, плюс
     * метаданные медиа, чтобы начальное медиа в Hello было аутентифицировано
     * 256-битным доменом. Legacy [helloPayload] не меняется — старые пиры
     * проверяют свою подпись по прежним байтам.
     */
    fun helloPayloadV2(
        roomId: String,
        deviceId: String,
        authToken: String,
        role: String,
        channelBinding: String = "",
        mediaName: String? = null,
        mediaSizeBytes: Long? = null,
        mediaDurationMs: Long? = null,
        mediaSha256: String? = null,
    ): ByteArray = build(
        "hello_v2",
        roomId,
        deviceId,
        authToken,
        role,
        channelBinding,
        mediaName,
        mediaSizeBytes?.toString(),
        mediaDurationMs?.toString(),
        mediaSha256,
    )

    fun chatPayload(
        roomId: String,
        senderId: String,
        id: String,
        sentAtMillis: Long,
        replyTo: String?,
        text: String,
        imageBase64: String?,
        imageChunks: Int?,
    ): ByteArray = build(
        "chat",
        roomId,
        senderId,
        id,
        sentAtMillis.toString(),
        replyTo,
        text,
        imageBase64,
        imageChunks?.toString(),
    )

    fun chunkPayload(
        roomId: String,
        senderId: String,
        messageId: String,
        index: Int,
        total: Int,
        data: String,
    ): ByteArray = build(
        "chunk",
        roomId,
        senderId,
        messageId,
        index.toString(),
        total.toString(),
        data,
    )

    fun editPayload(
        roomId: String,
        senderId: String,
        id: String,
        text: String,
    ): ByteArray = build("edit", roomId, senderId, id, text)

    fun deletePayload(
        roomId: String,
        senderId: String,
        id: String,
    ): ByteArray = build("delete", roomId, senderId, id)

    fun reactionPayload(
        roomId: String,
        senderId: String,
        messageId: String,
        emoji: String,
    ): ByteArray = build("reaction", roomId, senderId, messageId, emoji)

    fun ackPayload(
        roomId: String,
        senderId: String,
        id: String,
        read: Boolean,
        to: String,
    ): ByteArray = build("ack", roomId, senderId, id, read.toString(), to)

    fun playbackCommandPayload(
        roomId: String,
        senderId: String,
        action: String,
        positionMs: Long,
    ): ByteArray = build("playback_command", roomId, senderId, action, positionMs.toString())

    fun mediaUpdatePayload(
        roomId: String,
        senderId: String,
        name: String?,
        sizeBytes: Long?,
        durationMs: Long?,
        sha256: String?,
        requestAnchor: Boolean,
    ): ByteArray = build(
        "media_update",
        roomId,
        senderId,
        name,
        sizeBytes?.toString(),
        durationMs?.toString(),
        sha256,
        requestAnchor.toString(),
    )

    fun verify(
        publicKeyBase64: String?,
        payload: ByteArray,
        signatureBase64: String?,
    ): Boolean {
        if (publicKeyBase64.isNullOrBlank() || signatureBase64.isNullOrBlank()) {
            return false
        }
        return DeviceIdentityVerifier.verify(publicKeyBase64, payload, signatureBase64)
    }

    private fun build(tag: String, vararg parts: String?): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(TAG.toByteArray(Charsets.UTF_8))
        out.write(0)
        out.write(tag.toByteArray(Charsets.UTF_8))
        out.write(0)
        for (part in parts) {
            val bytes = (part ?: "").toByteArray(Charsets.UTF_8)
            out.write((bytes.size ushr 24) and 0xFF)
            out.write((bytes.size ushr 16) and 0xFF)
            out.write((bytes.size ushr 8) and 0xFF)
            out.write(bytes.size and 0xFF)
            out.write(bytes)
        }
        return out.toByteArray()
    }
}
