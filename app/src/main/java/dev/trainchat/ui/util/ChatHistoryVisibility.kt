package dev.trainchat.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.trainchat.chat.ChatRepository
import dev.trainchat.di.AppGraph

@Composable
internal fun canShowChatHistory(repository: ChatRepository): Boolean {
    val payload by AppGraph.connection.lastPayload.collectAsState()
    val room by repository.historyRoom.collectAsState()
    val issue by repository.historyIssue.collectAsState()
    return androidx.compose.runtime.remember(repository, payload, room, issue) {
        repository.isChatReady(room, issue)
    }
}
