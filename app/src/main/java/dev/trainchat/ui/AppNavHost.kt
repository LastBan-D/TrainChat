package dev.trainchat.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.trainchat.R
import dev.trainchat.chat.HistoryIssue
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.RoomHistoryIssue
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.di.InitialRouteAction
import dev.trainchat.di.OpenChatAction
import dev.trainchat.di.decideInitialRoute
import dev.trainchat.di.decideOpenChat
import dev.trainchat.ui.components.TcBottomNav
import dev.trainchat.ui.components.TcRootTabs
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.screens.CreateRoomScreen
import dev.trainchat.ui.screens.DiagnosticsScreen
import dev.trainchat.ui.screens.HomeScreen
import dev.trainchat.ui.screens.JoinRoomScreen
import dev.trainchat.ui.screens.LibraryScreen
import dev.trainchat.ui.screens.PlayerScreen
import dev.trainchat.ui.screens.RoomsScreen
import dev.trainchat.ui.screens.SettingsScreen
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.state.HomeStateHolder
import dev.trainchat.ui.state.JoinStateHolder
import dev.trainchat.ui.state.LibraryStateHolder
import dev.trainchat.ui.state.PlayerStateHolder
import dev.trainchat.ui.state.RoomsStateHolder
import dev.trainchat.ui.state.SettingsStateHolder

object Routes {
    const val HOME = "home"
    const val LIBRARY = "library"
    const val ROOMS = "rooms"
    const val SETTINGS = "settings"
    const val CREATE = "create"
    const val JOIN = "join"
    const val WATCH = "watch"
    const val CHAT = "chat"
    const val DIAGNOSTICS = "diagnostics"
}

private fun shouldShowNotificationRationale(
    context: android.content.Context,
    connectionStatus: ConnectionStatus,
): Boolean {
    if (connectionStatus != ConnectionStatus.Connected) return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
    if (SettingsStore.notificationPermissionAsked) return false
    return ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
}

@Suppress("CyclomaticComplexMethod", "LongMethod", "FunctionNaming")
@Composable
fun AppNavHost() {
    val navController = rememberNavController()
    val chatState = remember { ChatStateStore(AppGraph.chat, AppGraph.connection, AppGraph.transport) }
    val joinState = remember { JoinStateHolder(AppGraph.connection) }
    val homeState = remember {
        HomeStateHolder(
            connection = AppGraph.connection,
            chat = AppGraph.chat,
            lastSession = RoomHistoryRepository.lastSession,
            savedSessionUsable = AppGraph::hasSavedSession,
        )
    }
    val roomsState = remember {
        RoomsStateHolder(
            connection = AppGraph.connection,
            history = RoomHistoryRepository.entries,
            onClearHistory = RoomHistoryRepository::clearAsync,
        )
    }
    val libraryState = remember {
        LibraryStateHolder(
            connection = AppGraph.connection,
            releaseMovieGrant = AppGraph::releaseMovieGrantUnlessSelected,
            onEnsureMovieSha = AppGraph::ensureMovieSha,
            onSelectPickedMovie = AppGraph::selectPickedMovie,
            onSelectLibraryMovie = AppGraph::selectLibraryMovie,
            onSyncSelectedMovie = AppGraph::syncSelectedMovie,
        )
    }
    val settingsState = remember { SettingsStateHolder(AppGraph.connection, AppGraph.chat) }
    val playerState = remember {
        PlayerStateHolder(chatState, AppGraph.connection, AppGraph.sync) { player ->
            AppGraph.applyRemoteState(player)
        }
    }
    val openChatTick by AppGraph.openChatEvents.collectAsState()
    val joinRequest by AppGraph.connection.joinRequest.collectAsState()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route
    val showBottomBar = TcRootTabs.any { it.route == currentRoute }
    val context = LocalContext.current
    // Строку берём в composable-скоупе: `context.getString` внутри
    // LaunchedEffect не учитывает смену конфигурации (lint:
    // LocalContextGetResourceValueCall) и даёт устаревший язык.
    val roomClosedText = stringResource(R.string.toast_room_closed)
    val connectionStatus by AppGraph.connection.status.collectAsState()
    val historyLoaded by RoomHistoryRepository.loaded.collectAsState()
    val pendingOpenChat by AppGraph.pendingOpenChat.collectAsState()
    val chatHistoryRoom by AppGraph.chat.historyRoom.collectAsState()
    var initialRouteHandled by remember { mutableStateOf(false) }
    var restoreRequested by remember { mutableStateOf(false) }
    var showNotificationRationale by remember { mutableStateOf(false) }
    var showNotificationDenied by remember { mutableStateOf(false) }
    var playerFullscreen by remember { mutableStateOf(false) }
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        showNotificationDenied = !granted
        if (granted) AppGraph.refreshSessionNotification()
    }

    // Запрашиваем уведомления только после подключения: три permission-диалога
    // при первом запуске мешали диалогу Nearby Wi-Fi.
    LaunchedEffect(connectionStatus) {
        if (shouldShowNotificationRationale(context, connectionStatus)) {
            showNotificationRationale = true
        }
    }

    fun openNotificationSettings() {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:${context.packageName}".toUri(),
                ),
            )
        }
    }

    fun goHome() {
        navController.navigate(Routes.HOME) {
            popUpTo(Routes.HOME) { inclusive = false }
            launchSingleTop = true
        }
    }

    fun navigateSingle(route: String) {
        navController.navigate(route) { launchSingleTop = true }
    }

    // Защищённый маршрут (chat/watch/join/create), восстановленный системой
    // после kill процесса, не должен открываться без комнаты: либо один раз
    // восстанавливаем сохранённую сессию, либо уходим на Home.
    LaunchedEffect(historyLoaded, currentRoute, connectionStatus) {
        if (initialRouteHandled) return@LaunchedEffect
        val action = decideInitialRoute(
            historyLoaded = historyLoaded,
            currentRoute = currentRoute,
            status = connectionStatus,
            hasSavedSession = AppGraph.hasSavedSession(),
        )
        when (action) {
            InitialRouteAction.WAIT -> Unit
            InitialRouteAction.STAY -> initialRouteHandled = true
            InitialRouteAction.RESTORE_SESSION -> {
                initialRouteHandled = true
                restoreRequested = true
                AppGraph.restoreLastSession()
            }
            InitialRouteAction.GO_HOME -> {
                initialRouteHandled = true
                goHome()
            }
        }
    }

    // Переход в чат из уведомления: одноразовое событие. Без активной
    // комнаты не открываем пустой Chat; при сохранённой сессии сначала
    // восстанавливаем её и откроем чат после загрузки истории.
    LaunchedEffect(openChatTick, historyLoaded, currentRoute, connectionStatus) {
        if (openChatTick <= 0) return@LaunchedEffect
        val routeReady = historyLoaded && currentRoute != null
        val action = decideOpenChat(
            routeKnown = routeReady,
            chatReady = AppGraph.isChatSessionReady(),
            hasSavedSession = AppGraph.hasSavedSession(),
            status = connectionStatus,
        )
        if (action == OpenChatAction.WAIT_FOR_ROUTE) return@LaunchedEffect
        AppGraph.consumeOpenChat(openChatTick)
        when (action) {
            OpenChatAction.OPEN_CHAT -> navController.navigate(Routes.CHAT) { launchSingleTop = true }
            OpenChatAction.RESTORE_AND_OPEN -> {
                AppGraph.markPendingOpenChat(true)
                val host = AppGraph.restoreLastSession()
                restoreRequested = true
                if (currentRoute == Routes.HOME) {
                    navController.navigate(if (host) Routes.CREATE else Routes.JOIN) {
                        launchSingleTop = true
                    }
                }
            }
            OpenChatAction.GO_HOME -> {
                AppGraph.markPendingOpenChat(false)
                if (currentRoute != Routes.HOME) goHome()
            }
            OpenChatAction.WAIT_FOR_ROUTE -> Unit
        }
    }

    LaunchedEffect(pendingOpenChat, chatHistoryRoom, connectionStatus) {
        if (!pendingOpenChat) return@LaunchedEffect
        if (AppGraph.isChatSessionReady()) {
            AppGraph.markPendingOpenChat(false)
            restoreRequested = false
            navController.navigate(Routes.CHAT) { launchSingleTop = true }
        } else if (connectionStatus == ConnectionStatus.Failed ||
            connectionStatus == ConnectionStatus.RoomClosed
        ) {
            // Terminal restore outcome: never auto-open Chat on a later room.
            AppGraph.markPendingOpenChat(false)
            restoreRequested = false
            if (connectionStatus == ConnectionStatus.Failed) goHome()
        }
    }

    // Неудачное восстановление не оставляет пользователя на мёртвом Chat/Player.
    LaunchedEffect(connectionStatus, currentRoute, restoreRequested) {
        if (connectionStatus == ConnectionStatus.Connected) {
            restoreRequested = false
        } else if (connectionStatus == ConnectionStatus.Failed && restoreRequested) {
            restoreRequested = false
            AppGraph.markPendingOpenChat(false)
            if (currentRoute == Routes.CHAT || currentRoute == Routes.WATCH) goHome()
        }
    }

    // Сессия завершена (кнопка в шторке, закрытие комнаты собеседником или
    // локальное отключение): возвращаемся на главный экран, а не оставляем
    // пользователя на экране плеера/комнаты без соединения.
    var sessionWasActive by remember { mutableStateOf(false) }
    LaunchedEffect(connectionStatus) {
        val decision = decideSessionEnd(sessionWasActive, connectionStatus)
        sessionWasActive = decision.newSessionWasActive
        if (decision.navigateHome) {
            AppGraph.markPendingOpenChat(false)
            restoreRequested = false
            if (decision.showRoomClosedToast) {
                Toast.makeText(context, roomClosedText, Toast.LENGTH_SHORT).show()
                // RoomClosed нужен был только для сообщения и перехода на главный.
                // Дальше приложение должно быть в обычном спящем режиме (Idle),
                // иначе на главной остаётся карточка «Открыть комнату».
                AppGraph.connection.disconnect()
            }
            navController.navigate(Routes.HOME) {
                popUpTo(Routes.HOME) { inclusive = false }
                launchSingleTop = true
            }
        }
    }

    fun openRoot(route: String) {
        navController.navigate(route) {
            popUpTo(Routes.HOME) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        contentWindowInsets = if (currentRoute == Routes.WATCH && playerFullscreen) {
            WindowInsets(0, 0, 0, 0)
        } else {
            ScaffoldDefaults.contentWindowInsets
        },
        topBar = { if (currentRoute != Routes.WATCH || !playerFullscreen) HistoryStatus() },
        bottomBar = {
            if (showBottomBar) {
                TcBottomNav(
                    currentRoute = currentRoute,
                    onNavigate = ::openRoot,
                )
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier.fillMaxSize().padding(innerPadding).consumeWindowInsets(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            NavHost(
                navController = navController,
                startDestination = Routes.HOME,
                modifier = if (currentRoute == Routes.WATCH && playerFullscreen) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.widthIn(max = 960.dp).fillMaxHeight()
                },
            ) {
                composable(Routes.HOME) {
                    HomeScreen(
                        onCreateRoom = { navigateSingle(Routes.CREATE) },
                        onJoinRoom = { navigateSingle(Routes.JOIN) },
                        onLibrary = { openRoot(Routes.LIBRARY) },
                        onRooms = { openRoot(Routes.ROOMS) },
                        onWatch = { navigateSingle(Routes.WATCH) },
                        onOpenChat = { navigateSingle(Routes.CHAT) },
                        onRestoreSession = {
                            if (AppGraph.hasSavedSession()) {
                                val host = AppGraph.restoreLastSession()
                                navigateSingle(if (host) Routes.CREATE else Routes.JOIN)
                            }
                        },
                        state = homeState,
                    )
                }

                composable(Routes.LIBRARY) {
                    LibraryScreen(
                        onOpenPlayer = {
                            if (navController.previousBackStackEntry?.destination?.route == Routes.WATCH) {
                                navController.popBackStack()
                            } else {
                                navigateSingle(Routes.WATCH)
                            }
                        },
                        state = libraryState,
                    )
                }

                composable(Routes.ROOMS) {
                    RoomsScreen(
                        onCreateRoom = { navigateSingle(Routes.CREATE) },
                        onJoinRoom = { navigateSingle(Routes.JOIN) },
                        onOpenWatch = { navigateSingle(Routes.WATCH) },
                        onOpenChat = { navigateSingle(Routes.CHAT) },
                        state = roomsState,
                    )
                }

                composable(Routes.SETTINGS) {
                    SettingsScreen(
                        onDiagnostics = { navigateSingle(Routes.DIAGNOSTICS) },
                        state = settingsState,
                    )
                }

                composable(Routes.CREATE) {
                    CreateRoomScreen(onBack = { navController.popBackStack() })
                }

                composable(Routes.JOIN) {
                    JoinRoomScreen(
                        onBack = { navController.popBackStack() },
                        onOpenChat = { navigateSingle(Routes.CHAT) },
                        onOpenWatch = { navigateSingle(Routes.WATCH) },
                        state = joinState,
                    )
                }

                composable(Routes.WATCH) {
                    PlayerScreen(
                        onBack = { navController.popBackStack() },
                        onOpenChat = { navigateSingle(Routes.CHAT) },
                        onOpenSettings = { navigateSingle(Routes.SETTINGS) },
                        onOpenDiagnostics = { navigateSingle(Routes.DIAGNOSTICS) },
                        onOpenLibrary = { navigateSingle(Routes.LIBRARY) },
                        onFullscreenChange = { playerFullscreen = it },
                        state = playerState,
                    )
                }

                composable(Routes.CHAT) {
                    ChatScreen(onBack = { navController.popBackStack() }, state = chatState)
                }

                composable(Routes.DIAGNOSTICS) {
                    DiagnosticsScreen(onBack = { navController.popBackStack() })
                }
            }
        }
    }

    if (showNotificationRationale) {
        AlertDialog(
            onDismissRequest = { showNotificationRationale = false },
            title = { Text(stringResource(R.string.notifications_permission_title)) },
            text = { Text(stringResource(R.string.notifications_permission_body)) },
            confirmButton = {
                TextButton(onClick = {
                    SettingsStore.notificationPermissionAsked = true
                    showNotificationRationale = false
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }) {
                    Text(stringResource(R.string.common_allow))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showNotificationRationale = false
                }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (showNotificationDenied) {
        val activity = context as? android.app.Activity
        val canRequestAgain = activity?.shouldShowRequestPermissionRationale(
            Manifest.permission.POST_NOTIFICATIONS,
        ) == true
        AlertDialog(
            onDismissRequest = { showNotificationDenied = false },
            title = { Text(stringResource(R.string.notifications_permission_title)) },
            text = { Text(stringResource(R.string.notifications_permission_denied)) },
            confirmButton = {
                TextButton(onClick = {
                    showNotificationDenied = false
                    if (canRequestAgain) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        openNotificationSettings()
                    }
                }) {
                    Text(
                        stringResource(
                            if (canRequestAgain) R.string.notifications_permission_retry else R.string.common_open_settings,
                        ),
                    )
                }
            },
            dismissButton = {
                if (canRequestAgain) {
                    TextButton(onClick = {
                        showNotificationDenied = false
                        openNotificationSettings()
                    }) {
                        Text(stringResource(R.string.common_open_settings))
                    }
                }
            },
        )
    }

    joinRequest?.let { request ->
        AlertDialog(
            onDismissRequest = { AppGraph.connection.approveJoin(request, false) },
            title = { Text(stringResource(R.string.dialog_join_request_title)) },
            text = {
                val name = request.peer.name.ifBlank { stringResource(R.string.common_peer) }
                Text(stringResource(R.string.dialog_join_request_message, name))
            },
            confirmButton = {
                TextButton(onClick = { AppGraph.connection.approveJoin(request, true) }) {
                    Text(stringResource(R.string.action_approve))
                }
            },
            dismissButton = {
                TextButton(onClick = { AppGraph.connection.approveJoin(request, false) }) {
                    Text(stringResource(R.string.action_reject))
                }
            },
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun HistoryStatus() {
    val chatIssue by AppGraph.chat.historyIssue.collectAsState()
    val roomsIssue by RoomHistoryRepository.issue.collectAsState()
    if (chatIssue == null && roomsIssue == null) return

    Column(modifier = Modifier.statusBarsPadding()) {
        val chatMessage = when (chatIssue) {
            HistoryIssue.Read -> R.string.chat_history_read_error
            HistoryIssue.Save, HistoryIssue.Switch -> R.string.chat_history_save_error
            HistoryIssue.Clear -> R.string.chat_history_clear_error
            null -> null
        }
        chatMessage?.let { HistoryError(it, AppGraph::retryChatHistory) }

        val roomsMessage = when (roomsIssue) {
            RoomHistoryIssue.Read -> R.string.rooms_history_read_error
            RoomHistoryIssue.Save -> R.string.rooms_history_save_error
            RoomHistoryIssue.Clear -> R.string.rooms_history_clear_error
            null -> null
        }
        roomsMessage?.let { HistoryError(it, RoomHistoryRepository::retryAsync) }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun HistoryError(message: Int, onRetry: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.errorContainer) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(message), modifier = Modifier.weight(1f))
            TextButton(onClick = onRetry) {
                Text(stringResource(R.string.action_retry))
            }
        }
    }
}
