package dev.trainchat.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.trainchat.chat.ChatRepository

@Composable
internal fun canShowChatHistory(repository: ChatRepository): Boolean {
    val room by repository.historyRoom.collectAsState()
    val issue by repository.historyIssue.collectAsState()
    return androidx.compose.runtime.remember(repository, room, issue) {
        repository.isChatReady(room, issue)
    }
}
