package dev.trainchat.ui.chat

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.ui.screens.ChatAutoscrollPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Composable
internal fun rememberChatAutoscroll(listState: LazyListState): MutableState<Boolean> {
    val followBottom = remember(listState) { mutableStateOf(true) }
    val isDragged by listState.interactionSource.collectIsDraggedAsState()
    // Меняем режим только по окончании жеста, после проверки позиции списка.
    var dragInProgress by remember(listState) { mutableStateOf(false) }
    LaunchedEffect(listState, isDragged) {
        if (isDragged) {
            dragInProgress = true
            followBottom.value = false
        } else if (dragInProgress) {
            followBottom.value = ChatAutoscrollPolicy.followBottomAfterDrag(listState.canScrollForward)
            dragInProgress = false
        }
    }
    LaunchedEffect(listState) {
        var previousIndex = listState.firstVisibleItemIndex
        var previousOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }.collect { (index, offset) ->
            if (index < previousIndex || (index == previousIndex && offset < previousOffset)) {
                if (listState.canScrollForward) followBottom.value = false
            } else if (!listState.canScrollForward) {
                followBottom.value = true
            }
            previousIndex = index
            previousOffset = offset
        }
    }
    return followBottom
}

internal fun olderHistoryAction(
    scope: CoroutineScope,
    repository: ChatRepository,
    listState: LazyListState,
): () -> Unit = {
    val retry = repository.olderHistoryIssue.value
    if ((repository.hasOlder.value || retry) && !repository.loadingOlder.value) {
        scope.launch { loadHistoryKeepingAnchor(repository, listState, retry = retry) }
    }
}

internal suspend fun loadHistoryKeepingAnchor(
    repository: ChatRepository,
    listState: LazyListState,
    newer: Boolean = false,
    retry: Boolean = false,
): Boolean {
    val before = repository.messages.value
    val headerOffset = if (repository.hasOlder.value || repository.olderHistoryIssue.value) 1 else 0
    val anchor = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index >= headerOffset }
    val loaded = when {
        newer -> repository.loadNewer()
        retry -> repository.retryOlder()
        else -> repository.loadOlder()
    }
    if (!loaded || anchor == null || repository.messages.value === before) return loaded
    val after = repository.messages.value
    val newIndex = after.indexOfFirst { it.id == anchor.key }
    val newHeaderOffset = if (repository.hasOlder.value || repository.olderHistoryIssue.value) 1 else 0
    if (newIndex >= 0) {
        listState.requestScrollToItem(newIndex + newHeaderOffset, -anchor.offset)
    } else {
        val previousEdge = if (newer) before.lastOrNull() else before.firstOrNull()
        val index = after.indexOfFirst { it.id == previousEdge?.id }.coerceAtLeast(0)
        if (after.isNotEmpty()) listState.requestScrollToItem(index + newHeaderOffset)
    }
    return true
}

@Composable
@Suppress("FunctionNaming")
internal fun NewerHistoryControls(loading: Boolean, onNewer: () -> Unit, onRecent: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        TextButton(onClick = onNewer, enabled = !loading) { Text(stringResource(R.string.chat_load_newer)) }
        TextButton(onClick = onRecent, enabled = !loading) { Text(stringResource(R.string.chat_jump_to_latest)) }
    }
}
