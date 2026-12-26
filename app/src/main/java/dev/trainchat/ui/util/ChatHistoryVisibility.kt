package dev.trainchat.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.trainchat.chat.ChatRepository
import kotlinx.coroutines.flow.StateFlow

@Composable
internal fun canShowChatHistory(repository: ChatRepository, requestedRoom: StateFlow<Any?>): Boolean {
    val request by requestedRoom.collectAsState()
    val room by repository.historyRoom.collectAsState()
    val issue by repository.historyIssue.collectAsState()
    return androidx.compose.runtime.remember(repository, room, issue, request) {
        repository.isChatReady(room, issue)
    }
}
