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
    /** Peer identity the outgoing message was addressed to (queue ownership). */
    val recipientKey: String? = null,
    /** Incoming photo header whose chunks have not been assembled yet. */
    val imagePending: Boolean = false,
    /** Idempotency keys (`sender|message|emoji`) already counted in [reactions]. */
    val reactionKeys: List<String> = emptyList(),
)

/** True while the record is only a photo caption without the expected image bytes. */
val ChatMessage.hasIncompleteImage: Boolean
    get() = imagePending && imageBase64 == null

/** A failed incoming transfer can be retried, but is no longer waiting for the user. */
val ChatMessage.isUnreadIncoming: Boolean
    get() = !isMine && !isSystem && status != MessageStatus.Read && !(hasIncompleteImage && status == MessageStatus.Failed)
