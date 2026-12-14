package dev.trainchat.proto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val PROTOCOL_VERSION: Int = 4

enum class Role { HOST, GUEST }

@Serializable
data class Participant(
    val id: String,
    val name: String,
    val isHost: Boolean = false,
    val ready: Boolean = false,
)

@Serializable
@SerialName("participants")
data class RoomParticipants(
    val participants: List<Participant>,
) : Message()

@Serializable
@SerialName("ready")
data class ReadyState(val ready: Boolean) : Message()

@Serializable
@SerialName("reaction")
data class Reaction(
    val messageId: String,
    val emoji: String,
    val senderId: String? = null,
    val senderName: String? = null,
    /** Публичный ключ автора реакции (X.509 DER, base64). */
    val senderKey: String? = null,
    /** SHA256withECDSA по [MessageSigner.reactionPayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("system")
data class SystemEvent(
    val kind: String,
    val actorName: String? = null,
    val atMillis: Long = 0L,
) : Message()

/**
 * Идентичность локального фильма. SHA-256 может быть null, пока файл ещё
 * не прохеширован; для предупреждения достаточно размера/длительности.
 */
@Serializable
data class MediaInfo(
    val name: String? = null,
    val sizeBytes: Long? = null,
    val durationMs: Long? = null,
    val sha256: String? = null,
) {
    /** @return true — похоже на тот же файл; false — есть уверенное расхождение. */
    fun sameAs(other: MediaInfo): Boolean {
        if (sha256 != null && other.sha256 != null) return sha256 == other.sha256
        if (sizeBytes != null && other.sizeBytes != null && sizeBytes != other.sizeBytes) return false
        if (durationMs != null && other.durationMs != null && durationMs != other.durationMs) return false
        if (sizeBytes != null && other.sizeBytes != null) return true
        return name != null && name == other.name
    }
}

/**
 * Сообщения протокола. Кодируются в CBOR (компактный бинарный формат),
 * упаковываются в кадр [dev.trainchat.transport.FrameCodec] и уходят по Wi-Fi.
 *
 * Полиморфизм: kotlinx.serialization пишет тип в поле `t`, поэтому добавление
 * новых сообщений не ломает старые версии приложения.
 */
@Serializable
sealed class Message

@Serializable
@SerialName("hello")
data class Hello(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val role: Role,
    val deviceName: String,
    /** Стабильный идентификатор участника в комнате. */
    val deviceId: String? = null,
    /**
     * Секрет установки ГОСТЯ: хост запоминает его после одобрения и больше
     * не спрашивает — по нему работает reconnect без повторного approve.
     * id из Hello подделать может любой участник, а этот токен другим
     * гостям не передаётся.
     *
     * Для роли [Role.HOST] поле всегда null: хост не отправляет свой
     * install-секрет вообще, иначе install-wide токен читал бы любой
     * подключившийся до одобрения.
     */
    val authToken: String? = null,
    /** Имя/размер/длительность и SHA-256 выбранного фильма. */
    val media: MediaInfo? = null,
    /** Публичный ключ подписи установки (X.509 DER, base64). */
    val signingKey: String? = null,
    /** Владение ключом: подпись канонического Hello. */
    val keyProof: String? = null,
) : Message()

@Serializable
@SerialName("welcome")
data class Welcome(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val deviceName: String,
    val media: MediaInfo? = null,
) : Message()

@Serializable
@SerialName("media_update")
data class MediaUpdate(
    val media: MediaInfo? = null,
) : Message()

@Serializable
@SerialName("ping")
data class Ping(
    val nonce: Long,
    val sentAtNanos: Long,
) : Message()

@Serializable
@SerialName("pong")
data class Pong(
    val nonce: Long,
    val receivedAtNanos: Long,
    val sentAtNanos: Long,
) : Message()

@Serializable
@SerialName("bye")
data class Bye(val reason: String? = null) : Message()

@Serializable
@SerialName("chat")
data class ChatMessageWire(
    val id: String,
    val text: String,
    val sentAtMillis: Long,
    val replyTo: String? = null,
    val imageBase64: String? = null,
    /** Если фото большое — сколько частей будет следом. */
    val imageChunks: Int? = null,
    val senderId: String? = null,
    val senderName: String? = null,
    val senderKey: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.chatPayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("chat_image_chunk")
data class ChatImageChunk(
    val messageId: String,
    val index: Int,
    val total: Int,
    val data: String,
    /** Автор заголовка; хост проставляет его при ретрансляции. */
    val senderId: String? = null,
    val senderKey: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.chunkPayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("chat_ack")
data class ChatAck(
    val id: String,
    val read: Boolean = false,
    val senderId: String? = null,
    val senderKey: String? = null,
    /** Автор подтверждаемого сообщения: ack принимается только адресатом. */
    val to: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.ackPayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("typing")
data class Typing(
    val active: Boolean,
    val senderId: String? = null,
    val senderName: String? = null,
) : Message()

@Serializable
@SerialName("chat_edit")
data class ChatEdit(
    val id: String,
    val text: String,
    val senderId: String? = null,
    val senderKey: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.editPayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("chat_delete")
data class ChatDelete(
    val id: String,
    val senderId: String? = null,
    val senderKey: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.deletePayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("anchor")
data class PlaybackAnchorMessage(
    val positionMs: Long,
    val hostTimeNanos: Long,
    val playing: Boolean,
) : Message()

@Serializable
enum class PlaybackAction { PLAY, PAUSE, SEEK }

@Serializable
@SerialName("playback_command")
data class PlaybackCommand(
    val action: PlaybackAction,
    val positionMs: Long,
    val senderId: String? = null,
    val senderKey: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.playbackCommandPayload]. */
    val signature: String? = null,
) : Message()

@Serializable
@SerialName("error")
data class ProtocolError(val code: String, val detail: String? = null) : Message()
