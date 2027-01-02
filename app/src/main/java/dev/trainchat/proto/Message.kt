package dev.trainchat.proto

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

const val PROTOCOL_VERSION: Int = 4

typealias Role = dev.trainchat.model.Role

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
    val kind: SystemEventKind,
    val actorName: String? = null,
    val atMillis: Long = 0L,
) : Message()

/**
 * Идентичность локального фильма. Размер и имя помогают показать расхождение,
 * но только совпавший SHA-256 даёт достаточно данных для удалённого управления.
 */
enum class MediaCompatibility { Match, Mismatch, InsufficientMetadata }

@Serializable
data class MediaInfo(
    val name: String? = null,
    val sizeBytes: Long? = null,
    val durationMs: Long? = null,
    val sha256: String? = null,
) {
    /** Metadata can reject a mismatch; only equal content hashes confirm a match. */
    fun compatibilityWith(other: MediaInfo): MediaCompatibility {
        if (sha256 != null && other.sha256 != null) {
            return if (sha256 == other.sha256) MediaCompatibility.Match else MediaCompatibility.Mismatch
        }
        if (name != null && other.name != null && name != other.name) return MediaCompatibility.Mismatch
        if (sizeBytes != null && other.sizeBytes != null && sizeBytes != other.sizeBytes) {
            return MediaCompatibility.Mismatch
        }
        if (durationMs != null && other.durationMs != null && durationMs != other.durationMs) {
            return MediaCompatibility.Mismatch
        }
        return MediaCompatibility.InsufficientMetadata
    }

    /** @return true — похоже на тот же файл; false — уверенное расхождение или нехватка данных. */
    fun sameAs(other: MediaInfo): Boolean = compatibilityWith(other) == MediaCompatibility.Match
}

/** One decision shared by UI status and actual playback synchronization. */
fun mediaCompatibility(local: MediaInfo?, remote: MediaInfo?): MediaCompatibility = if (local == null || remote == null) {
    MediaCompatibility.InsufficientMetadata
} else {
    local.compatibilityWith(remote)
}

fun mediaSyncAllowed(local: MediaInfo?, remote: MediaInfo?): Boolean = mediaCompatibility(local, remote) == MediaCompatibility.Match

/**
 * Сообщения протокола. Кодируются в CBOR (компактный бинарный формат),
 * упаковываются в кадр [dev.trainchat.transport.FrameCodec] и уходят по Bluetooth LE.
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
    /**
     * Владение ключом: подпись канонического Hello в legacy-домене
     * `RoomId.ofPsk` (32 бита). Поле остаётся для совместимости с 2.4.0/2.4.1.
     */
    val keyProof: String? = null,
    /**
     * Владение ключом: подпись того же Hello в полном 256-битном домене
     * `RoomId.signingIdOfPsk`. Присутствует только у 2.4.2+; старые версии
     * игнорируют неизвестное поле CBOR. Наличие непустого поля означает, что
     * собеседник поддерживает 256-битный домен подписи.
     */
    val keyProofV2: String? = null,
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
    /** Optional hint for a peer that just became ready to request a fresh host anchor. */
    val requestAnchor: Boolean = false,
    /** Authenticated author of the media claim (device id from Hello). */
    val senderId: String? = null,
    val senderKey: String? = null,
    /** Подпись по [dev.trainchat.crypto.MessageSigner.mediaUpdatePayload]. */
    val signature: String? = null,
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
data class Bye(val reason: CloseReason? = null) : Message()

/** Системные события остаются строками на wire, неизвестные значения переживают round-trip. */
@Serializable(with = SystemEventKindSerializer::class)
sealed interface SystemEventKind {
    val wireValue: String

    data object Join : SystemEventKind {
        override val wireValue = "join"
    }
    data object Leave : SystemEventKind {
        override val wireValue = "leave"
    }
    data object Play : SystemEventKind {
        override val wireValue = "play"
    }
    data object Pause : SystemEventKind {
        override val wireValue = "pause"
    }
    data class Unknown(override val wireValue: String) : SystemEventKind

    companion object {
        fun fromWire(value: String): SystemEventKind = when (value) {
            "join" -> Join
            "leave" -> Leave
            "play" -> Play
            "pause" -> Pause
            else -> Unknown(value)
        }
    }
}

/** Причины штатного закрытия; незнакомая причина не ломает совместимость версий. */
@Serializable(with = CloseReasonSerializer::class)
sealed interface CloseReason {
    val wireValue: String

    data object Closed : CloseReason {
        override val wireValue = "closed"
    }
    data object RoomClosed : CloseReason {
        override val wireValue = "room_closed"
    }
    data object JoinRejected : CloseReason {
        override val wireValue = "join_rejected"
    }
    data object ApprovalTimeout : CloseReason {
        override val wireValue = "approval_timeout"
    }
    data object IdentityConflict : CloseReason {
        override val wireValue = "identity_conflict"
    }
    data class Unknown(override val wireValue: String) : CloseReason

    companion object {
        fun fromWire(value: String): CloseReason = when (value) {
            "closed" -> Closed
            "room_closed" -> RoomClosed
            "join_rejected" -> JoinRejected
            "approval_timeout" -> ApprovalTimeout
            "identity_conflict" -> IdentityConflict
            else -> Unknown(value)
        }
    }
}

object SystemEventKindSerializer : KSerializer<SystemEventKind> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("SystemEventKind", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: SystemEventKind) = encoder.encodeString(value.wireValue)
    override fun deserialize(decoder: Decoder): SystemEventKind = SystemEventKind.fromWire(decoder.decodeString())
}

object CloseReasonSerializer : KSerializer<CloseReason> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("CloseReason", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: CloseReason) = encoder.encodeString(value.wireValue)
    override fun deserialize(decoder: Decoder): CloseReason = CloseReason.fromWire(decoder.decodeString())
}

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
    /** Signature of the last guest PAUSE applied by this host in the current session. */
    val appliedPauseSignature: String? = null,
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
