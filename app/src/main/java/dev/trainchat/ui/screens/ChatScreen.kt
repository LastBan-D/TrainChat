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
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.media.ImageCompressor
import dev.trainchat.ui.chat.NewerHistoryControls
import dev.trainchat.ui.chat.loadHistoryKeepingAnchor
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
    val peerTyping by repository.peerTyping.collectAsState()
    val peer by state.peer.collectAsState()
    val participants by state.participants.collectAsState()
    val connectionState by state.connectionStatus.collectAsState()
    val deliveryIssue by state.deliveryIssue.collectAsState()
    val hasOlder by repository.hasOlder.collectAsState()
    val hasNewer by repository.hasNewer.collectAsState()
    val loadingOlder by repository.loadingOlder.collectAsState()
    val olderHistoryIssue by repository.olderHistoryIssue.collectAsState()

    val historyRoom by repository.historyRoom.collectAsState()
    // В Bundle сохраняем только строки/идентификаторы: ChatMessage содержит
    // тяжёлый imageBase64 и не годится для saved state.
    var draft by rememberSaveable { mutableStateOf("") }
    var replyToId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var photoRoom by rememberSaveable { mutableStateOf<String?>(null) }
    var lastRoom by rememberSaveable { mutableStateOf<String?>(null) }
    var copiedText by remember { mutableStateOf<String?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var confirmDisconnect by remember { mutableStateOf(false) }
    var submitInFlight by remember { mutableStateOf(false) }
    var greetingInFlight by remember { mutableStateOf(false) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val timeFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val byId = remember(messages) { messages.associateBy { it.id } }
    val replyTo = replyToId?.let { byId[it] }
    val editing = editingId?.let { byId[it] }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val retryActionText = stringResource(R.string.common_retry)
    val editFailedText = stringResource(R.string.chat_edit_failed)
    val resendFailedText = stringResource(R.string.chat_resend_failed)
    val deleteFailedText = stringResource(R.string.chat_delete_failed)
    val reactionFailedText = stringResource(R.string.chat_reaction_failed)
    val photoFailedText = stringResource(R.string.chat_photo_failed)
    val sendFailedText = stringResource(R.string.chat_send_failed)
    val loadOlderText = stringResource(R.string.chat_load_older)
    val loadingOlderText = stringResource(R.string.chat_loading_older)
    val showOlderHeader = hasOlder || loadingOlder || olderHistoryIssue
    val olderHistoryErrorText = stringResource(R.string.chat_older_history_error)
    val newerHistoryErrorText = stringResource(R.string.chat_newer_history_error)
    fun requestOlder() {
        if ((!hasOlder && !olderHistoryIssue) || loadingOlder) return
        scope.launch {
            loadHistoryKeepingAnchor(repository, listState, retry = olderHistoryIssue)
        }
    }
    val chatActionsLabel = stringResource(R.string.common_message_actions)
    val attachmentLabel = stringResource(R.string.common_message_attachment)
    val sendLabel = stringResource(R.string.common_send_message)
    val editLabel = stringResource(R.string.common_apply_edit)
    val greetingText = stringResource(R.string.chat_greeting_text)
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
            draft = ""
            replyToId = null
            editingId = null
        }
        lastRoom = room
    }
    LaunchedEffect(messages) {
        if (messages.isEmpty()) return@LaunchedEffect
        if (replyToId != null && replyToId !in byId) replyToId = null
        if (editingId != null && editingId !in byId) editingId = null
    }

    // Автопрокрутка «как в мессенджере»: следуем за новыми сообщениями, пока
    // пользователь сам не отлистал вверх. Своя отправка всегда возвращает вниз.
    var followBottom by rememberChatAutoscroll(listState)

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
    LaunchedEffect(listState.firstVisibleItemIndex, canLoadOlder, initialScrollDone) {
        if (initialScrollDone && canLoadOlder && listState.firstVisibleItemIndex <= 1) {
            requestOlder()
        }
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null && editingId == null && !submitInFlight) {
            val room = photoRoom
            // The user can type the next message while the image is being compressed.
            val caption = draft
            val replyId = replyToId
            submitInFlight = true
            scope.launch {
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
                        val sent = repository.sendImage(encoded, caption = caption, replyTo = replyId)
                        if (sent == null) {
                            snackbarHostState.showSnackbar(sendFailedText)
                        } else {
                            if (draft == caption) draft = ""
                            if (replyToId == replyId) replyToId = null
                            followBottom = true
                            if (hasNewer) repository.openRecentHistory()
                        }
                    } else if (encoded == null) {
                        snackbarHostState.showSnackbar(photoFailedText)
                    } else {
                        snackbarHostState.showSnackbar(sendFailedText)
                    }
                } finally {
                    submitInFlight = false
                }
            }
        }
    }

    MarkReadWhenResumed(messages = messages, repository = repository, visible = true)

    LaunchedEffect(draft) {
        if (draft.isNotBlank() && editing == null) {
            repository.notifyTyping()
        }
    }

    Scaffold(
        modifier = Modifier.imePadding(),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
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
        },
        bottomBar = {
            Column(modifier = Modifier.navigationBarsPadding()) {
                Text(
                    text = stringResource(R.string.chat_limits_hint),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                replyTo?.let { message ->
                    ComposerBanner(
                        label = stringResource(R.string.chat_reply_banner),
                        message = message,
                        onClose = { replyToId = null },
                    )
                }
                editing?.let { message ->
                    ComposerBanner(
                        label = stringResource(R.string.chat_editing_label),
                        message = message,
                        onClose = {
                            editingId = null
                            draft = ""
                        },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(
                        enabled = historyVisible && editingId == null && !submitInFlight,
                        onClick = {
                            photoRoom = repository.historyRoom.value
                            photoPicker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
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
                            val editingMessage = editing

                            scope.launch {
                                try {
                                    if (editingMessage != null) {
                                        val edited = repository.edit(editingMessage.id, text)
                                        if (edited) {
                                            if (draft == text) draft = ""
                                            if (editingId == editingMessage.id) editingId = null
                                        } else {
                                            val result = snackbarHostState.showSnackbar(editFailedText, retryActionText)
                                            if (result == androidx.compose.material3.SnackbarResult.ActionPerformed &&
                                                repository.edit(editingMessage.id, text)
                                            ) {
                                                if (draft == text) draft = ""
                                                if (editingId == editingMessage.id) editingId = null
                                            } else if (result == androidx.compose.material3.SnackbarResult.ActionPerformed) {
                                                snackbarHostState.showSnackbar(editFailedText)
                                            }
                                        }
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
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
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
            if (messages.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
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
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = 16.dp),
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
                                        TextButton(onClick = ::requestOlder) {
                                            Text(retryActionText)
                                        }
                                    }
                                } else {
                                    TextButton(onClick = ::requestOlder) {
                                        Text(loadOlderText)
                                    }
                                }
                            }
                        }
                    }
                    itemsIndexed(messages, key = { _, message -> message.id }) { index, message ->
                        val previous = messages.getOrNull(index - 1)
                        if (previous == null || !sameDay(previous.sentAtMillis, message.sentAtMillis)) {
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
                            MessageBubble(
                                message = message,
                                replied = message.replyTo?.let { byId[it] },
                                timeFormat = timeFormat,
                                onReply = {
                                    if (editingId != null) draft = ""
                                    editingId = null
                                    replyToId = message.id
                                },
                                onCopy = {
                                    copySensitiveClipboard(context, message.text)
                                    copiedText = message.text
                                },
                                onEdit = if (message.isMine && message.imageBase64 == null) {
                                    {
                                        replyToId = null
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
                    }
                }
            }
        }
    }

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

private val chatDayFormat = SimpleDateFormat("yyyyMMdd", Locale.US)

private fun sameDay(first: Long, second: Long): Boolean = chatDayFormat.format(Date(first)) == chatDayFormat.format(Date(second))

@Composable
private fun chatDateLabel(millis: Long): String {
    val today = chatDayFormat.format(Date())
    val day = chatDayFormat.format(Date(millis))
    return when (day) {
        today -> stringResource(R.string.chat_date_today)
        chatDayFormat.format(Date(System.currentTimeMillis() - 86_400_000L)) ->
            stringResource(R.string.chat_date_yesterday)
        // Локаль берём из конфигурации: Locale.getDefault() в composable
        // не наблюдается Compose и даёт устаревший язык до перезапуска
        // (lint: NonObservableLocale).
        else -> SimpleDateFormat("d MMMM yyyy", LocalConfiguration.current.locales[0])
            .format(Date(millis))
    }
}

@Composable
private fun ComposerBanner(
    label: String,
    message: ChatMessage,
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
                text = message.text.ifBlank { if (message.imageBase64 != null) photoLabel else stringResource(R.string.common_message) },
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
