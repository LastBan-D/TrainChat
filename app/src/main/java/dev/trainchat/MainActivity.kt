package dev.trainchat

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import dev.trainchat.ui.AppNavHost
import dev.trainchat.ui.theme.TrainChatTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            TrainChatTheme {
                AppNavHost()
            }
        }
    }
}
