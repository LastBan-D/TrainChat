package dev.trainchat

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.trainchat.di.AppGraph
import dev.trainchat.ui.AppNavHost
import dev.trainchat.ui.theme.TrainChatTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppGraph.init(applicationContext)
        handleIntent(intent)
        enableEdgeToEdge()

        setContent {
            TrainChatTheme {
                AppNavHost()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_CHAT, false) == true) {
            AppGraph.requestOpenChat()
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

    companion object {
        const val EXTRA_OPEN_CHAT = "open_chat"
    }
}
