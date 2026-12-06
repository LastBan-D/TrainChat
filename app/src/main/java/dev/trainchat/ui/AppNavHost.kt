package dev.trainchat.ui

import androidx.compose.runtime.Composable
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import dev.trainchat.ui.screens.HomeScreen
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.screens.DiagnosticsScreen
import dev.trainchat.ui.screens.LibraryScreen
import dev.trainchat.ui.screens.PairingScreen
import dev.trainchat.ui.screens.PlayerScreen
import dev.trainchat.ui.screens.SettingsScreen

object Routes {
    const val HOME = "home"
    const val PAIRING = "pairing"
    const val LIBRARY = "library"
    const val PLAYER = "player"
    const val CHAT = "chat"
    const val SETTINGS = "settings"
    const val DIAGNOSTICS = "diagnostics"
}

@Composable
fun AppNavHost() {
    val navController = rememberNavController()

    NavHost(
        navController = navController,
        startDestination = Routes.HOME,
    ) {
        composable(Routes.HOME) {
            HomeScreen(
                onCreateRoom = { navController.navigate(Routes.PAIRING) },
                onJoinRoom = { navController.navigate(Routes.PAIRING) },
                onLibrary = { navController.navigate(Routes.LIBRARY) },
                onChat = { navController.navigate(Routes.CHAT) },
                onSettings = { navController.navigate(Routes.SETTINGS) },
            )
        }

        composable(Routes.CHAT) {
            ChatScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.PAIRING) {
            PairingScreen(
                onBack = { navController.popBackStack() },
                onOpenChat = { navController.navigate(Routes.CHAT) },
            )
        }

        composable(Routes.LIBRARY) {
            LibraryScreen(
                onBack = { navController.popBackStack() },
                onOpenPlayer = { navController.navigate(Routes.PLAYER) },
            )
        }

        composable(Routes.SETTINGS) {
            SettingsScreen(
                onBack = { navController.popBackStack() },
                onDiagnostics = { navController.navigate(Routes.DIAGNOSTICS) },
            )
        }

        composable(Routes.DIAGNOSTICS) {
            DiagnosticsScreen(onBack = { navController.popBackStack() })
        }

        composable(Routes.PLAYER) {
            PlayerScreen(
                onBack = { navController.popBackStack() },
                onOpenChat = { navController.navigate(Routes.CHAT) },
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                onOpenDiagnostics = { navController.navigate(Routes.DIAGNOSTICS) },
            )
        }
    }
}
