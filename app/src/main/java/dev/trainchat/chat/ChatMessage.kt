package dev.trainchat.chat

/** Статус доставки моего сообщения. */
enum class MessageStatus {
    Sending,
    Sent,
    Delivered,
    Read,
    Failed,
}

/** Сообщение в интерфейсе чата. */
data class ChatMessage(
    val id: String,
    val text: String,
    val sentAtMillis: Long,
    val isMine: Boolean,
    val status: MessageStatus,
    val replyTo: String? = null,
)
