package dev.trainchat.ui.screens

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.trainchat.ui.state.ChatStateStore
import kotlinx.coroutines.CoroutineScope

internal class ChatEditor(
    val state: ChatStateStore,
    val scope: CoroutineScope,
    val snackbarHostState: SnackbarHostState,
    val listState: LazyListState,
    draftState: MutableState<String>,
    replyToIdState: MutableState<String?>,
    editingIdState: MutableState<String?>,
    savedDraftState: MutableState<String>,
    replyPreviewState: MutableState<String>,
    editPreviewState: MutableState<String>,
    photoRoomState: MutableState<String?>,
    followBottomState: MutableState<Boolean>,
) {
    var draft by draftState
    var replyToId by replyToIdState
    var editingId by editingIdState
    var savedDraft by savedDraftState
    var replyPreview by replyPreviewState
    var editPreview by editPreviewState

    fun finishEdit() {
        if (editingId == null) return
        editingId = null
        draft = savedDraft
        savedDraft = ""
        editPreview = ""
    }

    var photoRoom by photoRoomState
    var followBottom by followBottomState
    var copiedText by mutableStateOf<String?>(null)
    var submitInFlight by mutableStateOf(false)
    var photoInFlight by mutableStateOf(false)
    var greetingInFlight by mutableStateOf(false)
}
