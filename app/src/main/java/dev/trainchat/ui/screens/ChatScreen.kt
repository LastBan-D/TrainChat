package dev.trainchat.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.media.ImageCompressor
import dev.trainchat.ui.chat.NewerHistoryControls
import dev.trainchat.ui.chat.loadHistoryKeepingAnchor
import dev.trainchat.ui.chat.olderHistoryAction
import dev.trainchat.ui.chat.rememberChatAutoscroll
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.util.canShowChatHistory
import dev.trainchat.ui.util.clearSensitiveClipboardIfMatches
import dev.trainchat.ui.util.copySensitiveClipboard
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Suppress("DEPRECATION")
@Composable
fun ChatScreen(
    onBack: () -> Unit,
    state: ChatStateStore,
    greetingAction: (suspend () -> Unit)? = null,
) {
    val repository = state.repository
    val historyVisible = canShowChatHistory(repository, state.lastPayload)
    val storedMessages by repository.messages.collectAsState()
    val messages = if (historyVisible) storedMessages else emptyList()
    val connectionState by state.connectionStatus.collectAsState()
    val hasOlder by repository.hasOlder.collectAsState()
    val hasNewer by repository.hasNewer.collectAsState()
    val loadingOlder by repository.loadingOlder.collectAsState()
    val olderHistoryIssue by repository.olderHistoryIssue.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val byId = remember(messages) { messages.associateBy { it.id } }
    val showOlderHeader = hasOlder || loadingOlder || olderHistoryIssue
    val requestOlder = remember(scope, repository, listState) { olderHistoryAction(scope, repository, listState) }
    val draft = rememberSaveable { mutableStateOf("") }
    val reply = rememberSaveable { mutableStateOf<String?>(null) }
    val editing = rememberSaveable { mutableStateOf<String?>(null) }
    val savedDraft = rememberSaveable { mutableStateOf("") }
    val replyPreview = rememberSaveable { mutableStateOf("") }
    val editPreview = rememberSaveable { mutableStateOf("") }
    val photoRoom = rememberSaveable { mutableStateOf<String?>(null) }
    val followBottom = rememberChatAutoscroll(listState)
    val editor = remember(state, scope, listState, followBottom) {
        ChatEditor(
            state, scope, snackbarHostState, listState, draft, reply, editing,
            savedDraft, replyPreview, editPreview, photoRoom, followBottom,
        )
    }
    editor.ChatEffects(messages)
    editor.ChatScroll(messages, hasNewer, showOlderHeader, requestOlder)
    val pickPhoto = editor.rememberPhotoPicker(hasNewer)
    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = { editor.ChatHeader(onBack, connectionState) },
        bottomBar = { editor.ChatInput(historyVisible, hasNewer, byId, pickPhoto) },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            editor.HistoryNavigation(connectionState, hasNewer, loadingOlder)
            if (messages.isEmpty()) {
                editor.EmptyChat(connectionState, greetingAction, Modifier.fillMaxWidth().weight(1f))
            } else {
                editor.ChatHistory(
                    messages,
                    byId,
                    showOlderHeader,
                    loadingOlder,
                    olderHistoryIssue,
                    requestOlder,
                    Modifier.fillMaxWidth().weight(1f).padding(horizontal = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun chatDateLabel(millis: Long): String = when (chatRelativeDay(millis, System.currentTimeMillis())) {
    ChatRelativeDay.Today -> stringResource(R.string.chat_date_today)
    ChatRelativeDay.Yesterday -> stringResource(R.string.chat_date_yesterday)
    ChatRelativeDay.Other -> {
        // Локаль берём из конфигурации: Locale.getDefault() в composable
        // не наблюдается Compose и даёт устаревший язык до перезапуска.
        SimpleDateFormat("d MMMM yyyy", LocalConfiguration.current.locales[0])
            .format(Date(millis))
    }
}

@Composable
private fun ComposerBanner(
    label: String,
    preview: String,
    onClose: () -> Unit,
) {
    val photoLabel = stringResource(R.string.common_photo)
    val closeBannerLabel = stringResource(R.string.common_close_banner)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = preview.ifBlank { photoLabel },
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        TextButton(
            onClick = onClose,
            modifier = Modifier.semantics {
                contentDescription = closeBannerLabel
            },
        ) { Text("✕") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatEditor.ChatHeader(onBack: () -> Unit, connectionState: ConnectionStatus) {
    val repository = state.repository
    val peerTyping by repository.peerTyping.collectAsState()
    val peer by state.peer.collectAsState()
    val participants by state.participants.collectAsState()
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    val chatActionsLabel = stringResource(R.string.common_message_actions)
    TopAppBar(
        title = {
            Column {
                Text(
                    if (participants.size > 2) {
                        stringResource(R.string.chat_room_title, participants.size)
                    } else {
                        peer?.name ?: stringResource(R.string.common_chat)
                    },
                )
                val subtitle = when {
                    connectionState != ConnectionStatus.Connected -> stringResource(R.string.chat_subtitle_not_connected)
                    peerTyping -> stringResource(R.string.chat_subtitle_typing)
                    participants.size > 2 -> stringResource(R.string.chat_subtitle_participants, participants.size)
                    else -> null
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.common_back)) } },
        actions = {
            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier = Modifier.semantics { contentDescription = chatActionsLabel },
                ) { Text("⋮") }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.common_disconnect_peer)) },
                        onClick = {
                            menuOpen = false
                            confirmDisconnect = true
                        },
                    )
                }
            }
        },
    )
    if (confirmDisconnect) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDisconnect = false },
            title = { Text(stringResource(R.string.common_confirm_disconnect_chat_title)) },
            text = { Text(stringResource(R.string.common_confirm_disconnect_chat_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDisconnect = false
                    state.closeRoom()
                }) { Text(stringResource(R.string.common_disconnect)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDisconnect = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun ChatEditor.ChatEffects(messages: List<ChatMessage>) {
    val repository = state.repository
    val deliveryIssue by state.deliveryIssue.collectAsState()
    val historyRoom by repository.historyRoom.collectAsState()
    var lastRoom by rememberSaveable { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val deliveryFailedText = pluralStringResource(
        R.plurals.chat_delivery_failed,
        deliveryIssue?.failedPeerIds?.size ?: 0,
        deliveryIssue?.failedPeerIds?.size ?: 0,
    )

    LaunchedEffect(deliveryIssue) {
        if (deliveryIssue != null) snackbarHostState.showSnackbar(deliveryFailedText)
    }

    DisposableEffect(lifecycle, context, copiedText) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                copiedText?.let { clearSensitiveClipboardIfMatches(context, it) }
                copiedText = null
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Смена комнаты сбрасывает черновик, но восстановление того же roomId
    // после process death — нет (historyRoom приходит асинхронно).
    LaunchedEffect(historyRoom) {
        val room = historyRoom ?: return@LaunchedEffect
        if (lastRoom != null && lastRoom != room) {
            finishEdit()
            draft = ""
            replyToId = null
            replyPreview = ""
        }
        lastRoom = room
    }
    val totalCount by repository.totalCount.collectAsState()
    LaunchedEffect(messages, replyToId, totalCount, historyRoom) {
        val room = historyRoom ?: return@LaunchedEffect
        val target = replyToId ?: return@LaunchedEffect
        if (messages.none { it.id == target } && !repository.containsReplyTarget(room, target)) {
            if (replyToId == target && room == repository.historyRoom.value) replyToId = null
        }
    }
    MarkReadWhenResumed(messages = messages, repository = repository, visible = true)

    LaunchedEffect(draft) {
        if (draft.isNotBlank() && editingId == null) {
            repository.notifyTyping()
        }
    }
}

@Composable
private fun ChatEditor.ChatScroll(messages: List<ChatMessage>, hasNewer: Boolean, showOlderHeader: Boolean, requestOlder: () -> Unit) {
    val repository = state.repository
    val hasOlder by repository.hasOlder.collectAsState()
    val loadingOlder by repository.loadingOlder.collectAsState()

    // Первый непустой список (восстановленная история или «Вернуться в
    // комнату») всегда открываем на последнем сообщении. История приходит
    // асинхронно, поэтому ждём именно первого непустого состояния, а не
    // первого кадра экрана.
    var initialScrollDone by remember { mutableStateOf(false) }
    val lastMessageId = messages.lastOrNull()?.id
    LaunchedEffect(messages.size, lastMessageId, hasNewer) {
        if (messages.isEmpty() || hasNewer) return@LaunchedEffect
        if (!initialScrollDone) {
            initialScrollDone = true
            followBottom = true
            // LazyColumn измеряется не сразу: прокручиваем после кадра и
            // повторяем, если список не доехал до конца (большая история).
            repeat(3) {
                withFrameNanos { }
                listState.scrollToItem(messages.lastIndex + if (showOlderHeader) 1 else 0)
                if (!listState.canScrollForward) return@LaunchedEffect
            }
            return@LaunchedEffect
        }
        if (!ChatAutoscrollPolicy.shouldScroll(messages.size, followBottom)) {
            return@LaunchedEffect
        }
        // Даём кадр на layout нового элемента: без этого прокрутка успевает
        // дойти только до прежнего «дна», и сообщение остаётся ниже.
        withFrameNanos { }
        if (followBottom) listState.animateScrollToItem(messages.lastIndex + if (showOlderHeader) 1 else 0)
    }

    val canLoadOlder = hasOlder && !hasNewer && !loadingOlder
    val nearStart by remember(listState) { derivedStateOf { listState.firstVisibleItemIndex <= 1 } }
    LaunchedEffect(nearStart, canLoadOlder, initialScrollDone) {
        if (initialScrollDone && canLoadOlder && nearStart) {
            requestOlder()
        }
    }
}

@Composable
private fun ChatEditor.rememberPhotoPicker(hasNewer: Boolean): () -> Unit {
    val repository = state.repository
    val context = LocalContext.current
    val photoFailedText = stringResource(R.string.chat_photo_failed)
    val sendFailedText = stringResource(R.string.chat_send_failed)
    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null && editingId == null && !submitInFlight && !photoInFlight) {
            val room = photoRoom
            // The user can type the next message while the image is being compressed.
            val caption = draft
            val replyId = replyToId
            submitInFlight = true
            photoInFlight = true
            scope.launch {
                var preparing = true
                try {
                    val encoded = try {
                        withContext(Dispatchers.IO) {
                            ImageCompressor.toBase64Jpeg(context, uri)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                    if (editingId != null || photoRoom != room || room != repository.historyRoom.value) return@launch
                    if (encoded != null && repository.isChatReady()) {
                        // The caption belongs to this photo, not to the next text.
                        // Release the text editor while the photo is on the wire.
                        if (draft == caption) draft = ""
                        if (replyToId == replyId) replyToId = null
                        preparing = false
                        submitInFlight = false
                        val sent = repository.sendImageFromEditor(encoded, caption = caption, replyTo = replyId)
                        if (sent == null) {
                            if (photoRoom == room && room == repository.historyRoom.value && draft.isEmpty() && !submitInFlight) {
                                draft = caption
                                if (replyToId == null) replyToId = replyId
                            }
                            snackbarHostState.showSnackbar(sendFailedText)
                        } else {
                            followBottom = true
                            if (hasNewer) repository.openRecentHistory()
                        }
                    } else if (encoded == null) {
                        snackbarHostState.showSnackbar(photoFailedText)
                    } else {
                        snackbarHostState.showSnackbar(sendFailedText)
                    }
                } finally {
                    if (preparing) submitInFlight = false
                    photoInFlight = false
                }
            }
        }
    }
    return {
        photoRoom = repository.historyRoom.value
        photoPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
        )
    }
}

private suspend fun ChatEditor.submitEdit(targetId: String, text: String, room: String?, failure: String, retry: String) {
    val repository = state.repository
    fun stillEditing() = editingId == targetId && draft == text && room == repository.historyRoom.value
    if (!repository.edit(targetId, text)) {
        val result = snackbarHostState.showSnackbar(failure, retry)
        if (result != androidx.compose.material3.SnackbarResult.ActionPerformed || !stillEditing()) return
        if (!repository.edit(targetId, text)) {
            snackbarHostState.showSnackbar(failure)
            return
        }
    }
    if (stillEditing()) finishEdit()
}

@Composable
private fun ChatEditor.ChatInput(historyVisible: Boolean, hasNewer: Boolean, byId: Map<String, ChatMessage>, pickPhoto: () -> Unit) {
    val repository = state.repository
    val editing = editingId
    val replyTo = replyToId.takeIf { editing == null }
    val retryActionText = stringResource(R.string.common_retry)
    val editFailedText = stringResource(R.string.chat_edit_failed)
    val sendFailedText = stringResource(R.string.chat_send_failed)
    val attachmentLabel = stringResource(R.string.common_message_attachment)
    val sendLabel = stringResource(R.string.common_send_message)
    val editLabel = stringResource(R.string.common_apply_edit)
    Column(modifier = Modifier.navigationBarsPadding()) {
        Text(
            text = stringResource(R.string.chat_limits_hint),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        replyTo?.let { id ->
            ComposerBanner(
                label = stringResource(R.string.chat_reply_banner),
                preview = byId[id]?.text ?: replyPreview,
                onClose = { replyToId = null },
            )
        }
        editing?.let { id ->
            ComposerBanner(
                label = stringResource(R.string.chat_editing_label),
                preview = byId[id]?.text ?: editPreview,
                onClose = { finishEdit() },
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                enabled = historyVisible && editingId == null && !submitInFlight && !photoInFlight,
                onClick = {
                    pickPhoto()
                },
            ) {
                Text(
                    "📎",
                    modifier = Modifier.semantics {
                        contentDescription = attachmentLabel
                    },
                )
            }
            ChatComposer(
                draft = draft,
                onDraftChange = { draft = it },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    if (submitInFlight) return@Button
                    submitInFlight = true
                    val text = draft
                    val replyId = replyToId
                    val targetId = editingId
                    val room = repository.historyRoom.value

                    scope.launch {
                        try {
                            if (room != repository.historyRoom.value) return@launch
                            if (targetId != null) {
                                submitEdit(targetId, text, room, editFailedText, retryActionText)
                            } else {
                                val sent = repository.send(text, replyTo = replyId)
                                if (sent == null) {
                                    snackbarHostState.showSnackbar(sendFailedText)
                                } else {
                                    if (draft == text) draft = ""
                                    if (replyToId == replyId) replyToId = null
                                    followBottom = true
                                    if (hasNewer) repository.openRecentHistory()
                                }
                            }
                        } finally {
                            submitInFlight = false
                        }
                    }
                },
                enabled = draft.isNotBlank() && historyVisible && !submitInFlight,
            ) {
                Text(
                    if (editing != null) "✓" else "→",
                    modifier = Modifier.semantics {
                        contentDescription = if (editing != null) editLabel else sendLabel
                    },
                )
            }
        }
    }
}

@Composable
private fun ChatEditor.HistoryNavigation(connectionState: ConnectionStatus, hasNewer: Boolean, loadingOlder: Boolean) {
    val repository = state.repository
    val newerHistoryErrorText = stringResource(R.string.chat_newer_history_error)
    if (connectionState != ConnectionStatus.Connected) {
        Surface(
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = if (connectionState == ConnectionStatus.Reconnecting) {
                    stringResource(R.string.chat_reconnecting)
                } else {
                    stringResource(R.string.chat_no_connection)
                },
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
    if (hasNewer) {
        NewerHistoryControls(
            loading = loadingOlder,
            onNewer = {
                scope.launch {
                    followBottom = false
                    if (!loadHistoryKeepingAnchor(repository, listState, newer = true)) {
                        snackbarHostState.showSnackbar(newerHistoryErrorText)
                    }
                }
            },
            onRecent = {
                scope.launch {
                    followBottom = true
                    if (!repository.openRecentHistory()) snackbarHostState.showSnackbar(newerHistoryErrorText)
                }
            },
        )
    }
}

@Composable
private fun ChatEditor.EmptyChat(connectionState: ConnectionStatus, greetingAction: (suspend () -> Unit)?, modifier: Modifier) {
    val repository = state.repository
    val sendFailedText = stringResource(R.string.chat_send_failed)
    val greetingText = stringResource(R.string.chat_greeting_text)
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = stringResource(R.string.chat_empty_title),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                text = stringResource(R.string.chat_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (connectionState == ConnectionStatus.Connected) {
                TextButton(
                    onClick = {
                        if (greetingInFlight) return@TextButton
                        greetingInFlight = true
                        scope.launch {
                            try {
                                if (greetingAction != null) {
                                    greetingAction()
                                } else if (repository.send(greetingText) == null) {
                                    snackbarHostState.showSnackbar(sendFailedText)
                                }
                            } finally {
                                greetingInFlight = false
                            }
                        }
                    },
                    enabled = !greetingInFlight,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Text(stringResource(R.string.chat_send_greeting))
                }
            }
        }
    }
}

@Composable
private fun ChatEditor.ChatItem(message: ChatMessage, replied: ChatMessage?, timeFormat: SimpleDateFormat) {
    val repository = state.repository
    val context = LocalContext.current
    val retryActionText = stringResource(R.string.common_retry)
    val resendFailedText = stringResource(R.string.chat_resend_failed)
    val deleteFailedText = stringResource(R.string.chat_delete_failed)
    val reactionFailedText = stringResource(R.string.chat_reaction_failed)
    MessageBubble(
        message = message,
        replied = replied,
        timeFormat = timeFormat,
        onReply = {
            finishEdit()
            replyPreview = message.text
            replyToId = message.id
        },
        onCopy = {
            copySensitiveClipboard(context, message.text)
            copiedText = message.text
        },
        onEdit = if (message.isMine && message.imageBase64 == null && message.recipientKey != null) {
            {
                if (editingId == null) savedDraft = draft
                editPreview = message.text
                editingId = message.id
                draft = message.text
            }
        } else {
            null
        },
        onRetry = if (message.isMine && message.status == MessageStatus.Failed) {
            {
                scope.launch {
                    if (!repository.retry(message.id)) {
                        snackbarHostState.showSnackbar(resendFailedText)
                    }
                }
            }
        } else {
            null
        },
        onReact = { emoji ->
            scope.launch {
                if (!repository.react(message.id, emoji)) {
                    val result = snackbarHostState.showSnackbar(reactionFailedText, retryActionText)
                    if (result == androidx.compose.material3.SnackbarResult.ActionPerformed &&
                        !repository.react(message.id, emoji)
                    ) {
                        snackbarHostState.showSnackbar(reactionFailedText)
                    }
                }
            }
        },
        onDelete = {
            scope.launch {
                if (!repository.delete(message.id)) {
                    val result = snackbarHostState.showSnackbar(deleteFailedText, retryActionText)
                    if (result == androidx.compose.material3.SnackbarResult.ActionPerformed &&
                        !repository.delete(message.id)
                    ) {
                        snackbarHostState.showSnackbar(deleteFailedText)
                    }
                }
            }
        },
    )
}

@Composable
private fun ChatEditor.ChatHistory(
    messages: List<ChatMessage>,
    byId: Map<String, ChatMessage>,
    showOlderHeader: Boolean,
    loadingOlder: Boolean,
    olderHistoryIssue: Boolean,
    requestOlder: () -> Unit,
    modifier: Modifier,
) {
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val retryActionText = stringResource(R.string.common_retry)
    val loadOlderText = stringResource(R.string.chat_load_older)
    val loadingOlderText = stringResource(R.string.chat_loading_older)
    val olderHistoryErrorText = stringResource(R.string.chat_older_history_error)
    LazyColumn(
        state = listState,
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(vertical = 12.dp),
    ) {
        if (showOlderHeader) {
            item(key = "older-history") {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    if (loadingOlder) {
                        Text(
                            text = loadingOlderText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (olderHistoryIssue) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                text = olderHistoryErrorText,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                            TextButton(onClick = requestOlder) {
                                Text(retryActionText)
                            }
                        }
                    } else {
                        TextButton(onClick = requestOlder) {
                            Text(loadOlderText)
                        }
                    }
                }
            }
        }
        itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
            val previous = messages.getOrNull(index - 1)
            if (previous == null || !sameChatDay(previous.sentAtMillis, message.sentAtMillis)) {
                Text(
                    text = chatDateLabel(message.sentAtMillis),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
            if (message.isSystem) {
                Text(
                    text = message.text,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                ChatItem(message, message.replyTo?.let { byId[it] }, timeFormat)
            }
        }
    }
}
