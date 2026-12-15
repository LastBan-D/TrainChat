package dev.trainchat.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** Статус доставки сообщения чата. */
enum class MessageStatus {
    Sending,
    Sent,
    Delivered,
    Read,
    Failed,
}

/** Неизменяемая запись, которую совместно используют UI и хранилище истории. */
@Immutable
@Serializable
data class ChatMessage(
    val id: String,
    val text: String,
    val sentAtMillis: Long,
    val isMine: Boolean,
    val status: MessageStatus,
    val replyTo: String? = null,
    val imageBase64: String? = null,
    val senderId: String? = null,
    val senderName: String? = null,
    val senderKey: String? = null,
    val isSystem: Boolean = false,
    val reactions: Map<String, Int> = emptyMap(),
)
