package dev.trainchat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import dev.trainchat.di.AppGraph
import dev.trainchat.ui.AppNavHost
import dev.trainchat.ui.theme.TrainChatTheme

class MainActivity : ComponentActivity() {

    private val requestNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* отказ не блокирует работу */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppGraph.init(applicationContext)
        enableEdgeToEdge()
        askForNotificationPermission()

        setContent {
            TrainChatTheme {
                AppNavHost()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppGraph.setAppVisible(true)
    }

    override fun onPause() {
        AppGraph.setAppVisible(false)
        super.onPause()
    }

    private fun askForNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
