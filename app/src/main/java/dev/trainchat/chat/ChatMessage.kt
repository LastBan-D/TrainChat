package dev.trainchat.chat

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** Статус доставки моего сообщения. */
enum class MessageStatus {
    Sending,
    Sent,
    Delivered,
    Read,
    Failed,
}

/**
 * Сообщение в интерфейсе чата.
 *
 * Помечено `@Immutable`, чтобы Compose мог пропускать рекомпозицию, когда
 * сообщение пришло из кэша без изменений. Поле `reactions` — обычный
 * `Map<String, Int>`, но это безопасно: маппа никогда не мутируется на месте,
 * `ChatRepository` всегда строит копию (`toMutableMap()`) и подставляет её
 * через `copy(reactions = ...)`. То есть идентичность объекта означает
 * неизменность всех полей, включая реакции.
 */
@Immutable
@Serializable
data class ChatMessage(
    val id: String,
    val text: String,
    val sentAtMillis: Long,
    val isMine: Boolean,
    val status: MessageStatus,
    val replyTo: String? = null,
    /** Фото, сжатое в JPEG и закодированное base64 (≤ ~180 КБ). */
    val imageBase64: String? = null,
    val senderId: String? = null,
    val senderName: String? = null,
    /** Ключ подписи автора (для привязки фото к отправителю). */
    val senderKey: String? = null,
    /** Системное событие комнаты: вход, выход, пауза и т.п. */
    val isSystem: Boolean = false,
    val reactions: Map<String, Int> = emptyMap(),
)
