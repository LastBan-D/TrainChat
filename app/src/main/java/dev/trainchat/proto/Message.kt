package dev.trainchat.proto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val PROTOCOL_VERSION: Int = 1

enum class Role { HOST, GUEST }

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
 * упаковываются в кадр [dev.trainchat.transport.FrameCodec] и уходят по Bluetooth.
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
    /** SHA-256 выбранного фильма, если он уже выбран. */
    val fileSha256: String? = null,
    /** Имя/размер/длительность выбранного фильма. */
    val media: MediaInfo? = null,
) : Message()

@Serializable
@SerialName("welcome")
data class Welcome(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val deviceName: String,
    val fileSha256: String? = null,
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

/** Пустой heartbeat: держит канал живым в простое. */
@Serializable
@SerialName("keepalive")
data object Keepalive : Message()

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
) : Message()

@Serializable
@SerialName("chat_image_chunk")
data class ChatImageChunk(
    val messageId: String,
    val index: Int,
    val total: Int,
    val data: String,
) : Message()

@Serializable
@SerialName("chat_ack")
data class ChatAck(
    val id: String,
    val read: Boolean = false,
) : Message()

@Serializable
@SerialName("typing")
data class Typing(val active: Boolean) : Message()

@Serializable
@SerialName("chat_edit")
data class ChatEdit(val id: String, val text: String) : Message()

@Serializable
@SerialName("chat_delete")
data class ChatDelete(val id: String) : Message()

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
) : Message()

@Serializable
@SerialName("error")
data class ProtocolError(val code: String, val detail: String? = null) : Message()
