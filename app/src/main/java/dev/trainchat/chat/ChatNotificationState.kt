package dev.trainchat.chat

import kotlinx.coroutines.flow.StateFlow

/** Chat state observed by background notification policy. */
interface ChatNotificationState {
    val messages: StateFlow<List<ChatMessage>>
    val notificationMessages: StateFlow<List<ChatMessage>> get() = messages
    val latestReceivedId: String? get() = notificationMessages.value.lastOrNull { !it.isMine && !it.isSystem }?.id
    val unread: StateFlow<Int>
    val currentRoomId: String?
}
