package dev.trainchat.ui.chat

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.trainchat.ui.screens.ChatAutoscrollPolicy

@Composable
internal fun rememberChatAutoscroll(listState: LazyListState): MutableState<Boolean> {
    val followBottom = remember(listState) { mutableStateOf(true) }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    // Меняем режим только по окончании жеста, после проверки позиции списка.
    var dragInProgress by remember(listState) { mutableStateOf(false) }
    LaunchedEffect(listState, isDragged) {
        if (isDragged) {
            dragInProgress = true
        } else if (dragInProgress) {
            followBottom.value = ChatAutoscrollPolicy.followBottomAfterDrag(listState.canScrollForward)
            dragInProgress = false
        }
    }
    return followBottom
}
