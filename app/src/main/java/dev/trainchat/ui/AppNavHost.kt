package dev.trainchat.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.di.AppGraph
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

@Composable
fun AppNavHost() {
    val navController = rememberNavController()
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
    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* отказ не блокирует локальный чат */ }

    // Запрашиваем уведомления только после подключения: три permission-диалога
    // при первом запуске мешали диалогу Nearby Wi-Fi.
    LaunchedEffect(connectionStatus) {
        if (connectionStatus == ConnectionStatus.Connected &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(openChatTick) {
        if (openChatTick > 0) {
            navController.navigate(Routes.CHAT) { launchSingleTop = true }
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
        bottomBar = {
            if (showBottomBar) {
                TcBottomNav(
                    currentRoute = currentRoute,
                    onNavigate = ::openRoot,
                )
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Routes.HOME,
            modifier = Modifier.padding(innerPadding),
        ) {
            composable(Routes.HOME) {
                HomeScreen(
                    onCreateRoom = { navController.navigate(Routes.CREATE) },
                    onJoinRoom = { navController.navigate(Routes.JOIN) },
                    onLibrary = { openRoot(Routes.LIBRARY) },
                    onRooms = { openRoot(Routes.ROOMS) },
                    onWatch = { navController.navigate(Routes.WATCH) },
                    onOpenChat = { navController.navigate(Routes.CHAT) },
                    onRestoreSession = {
                        if (AppGraph.hasSavedSession()) {
                            val host = AppGraph.restoreLastSession()
                            navController.navigate(if (host) Routes.CREATE else Routes.JOIN) {
                                launchSingleTop = true
                            }
                        }
                    },
                )
            }

            composable(Routes.LIBRARY) {
                LibraryScreen(
                    onOpenPlayer = { navController.navigate(Routes.WATCH) },
                )
            }

            composable(Routes.ROOMS) {
                RoomsScreen(
                    onCreateRoom = { navController.navigate(Routes.CREATE) },
                    onJoinRoom = { navController.navigate(Routes.JOIN) },
                    onOpenWatch = { navController.navigate(Routes.WATCH) },
                    onOpenChat = { navController.navigate(Routes.CHAT) },
                )
            }

            composable(Routes.SETTINGS) {
                SettingsScreen(
                    onDiagnostics = { navController.navigate(Routes.DIAGNOSTICS) },
                )
            }

            composable(Routes.CREATE) {
                CreateRoomScreen(onBack = { navController.popBackStack() })
            }

            composable(Routes.JOIN) {
                JoinRoomScreen(
                    onBack = { navController.popBackStack() },
                    onOpenChat = { navController.navigate(Routes.CHAT) },
                    onOpenWatch = { navController.navigate(Routes.WATCH) },
                )
            }

            composable(Routes.WATCH) {
                PlayerScreen(
                    onBack = { navController.popBackStack() },
                    onOpenChat = { navController.navigate(Routes.CHAT) },
                    onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                    onOpenDiagnostics = { navController.navigate(Routes.DIAGNOSTICS) },
                    onOpenLibrary = { navController.navigate(Routes.LIBRARY) },
                )
            }

            composable(Routes.CHAT) {
                ChatScreen(onBack = { navController.popBackStack() })
            }

            composable(Routes.DIAGNOSTICS) {
                DiagnosticsScreen(onBack = { navController.popBackStack() })
            }
        }
    }

    joinRequest?.let { request ->
        AlertDialog(
            onDismissRequest = { AppGraph.connection.approveJoin(false) },
            title = { Text(stringResource(R.string.dialog_join_request_title)) },
            text = { Text(stringResource(R.string.dialog_join_request_message, request.peer.name)) },
            confirmButton = {
                TextButton(onClick = { AppGraph.connection.approveJoin(true) }) {
                    Text(stringResource(R.string.action_approve))
                }
            },
            dismissButton = {
                TextButton(onClick = { AppGraph.connection.approveJoin(false) }) {
                    Text(stringResource(R.string.action_reject))
                }
            },
        )
    }
}
