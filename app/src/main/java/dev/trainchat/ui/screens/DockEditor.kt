package dev.trainchat.ui.screens

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.trainchat.chat.ChatRepository
import kotlinx.coroutines.CoroutineScope

internal class DockEditor(
    val repository: ChatRepository,
    val scope: CoroutineScope,
    val listState: LazyListState,
    val snackbarHostState: SnackbarHostState,
    draftState: MutableState<String>,
    followBottomState: MutableState<Boolean>,
) {
    var draft by draftState
    var followBottom by followBottomState
    var sendFailed by mutableStateOf(false)
    var sendInFlight by mutableStateOf(false)
}
