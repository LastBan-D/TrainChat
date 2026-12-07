package dev.trainchat.chat

import kotlinx.serialization.Serializable

/** Статус доставки моего сообщения. */
enum class MessageStatus {
    Sending,
    Sent,
    Delivered,
    Read,
    Failed,
}

/** Сообщение в интерфейсе чата. */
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
    /** Системное событие комнаты: вход, выход, пауза и т.п. */
    val isSystem: Boolean = false,
    val reactions: Map<String, Int> = emptyMap(),
)
