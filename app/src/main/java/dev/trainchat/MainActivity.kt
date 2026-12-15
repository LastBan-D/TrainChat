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
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_CHAT, false) == true) {
            // Extra потребляем один раз: пересоздание Activity или повторный
            // вход из recents не должны снова открывать чат.
            intent.removeExtra(EXTRA_OPEN_CHAT)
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
