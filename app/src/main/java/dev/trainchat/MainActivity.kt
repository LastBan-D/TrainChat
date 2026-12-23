package dev.trainchat

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.ui.AppNavHost
import dev.trainchat.ui.theme.TrainChatTheme

class MainActivity : ComponentActivity() {

    private var initFailed by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Та же политика, что в Application: сбой инициализации не роняет экран,
        // повторный init при следующем входе повторит попытку.
        initFailed = !tryInit()
        handleIntent(intent)
        enableEdgeToEdge()

        setContent {
            TrainChatTheme {
                if (initFailed) {
                    StartupRecoveryScreen(
                        onRetry = {
                            if (tryInit()) initFailed = false
                        },
                    )
                } else {
                    AppNavHost()
                }
            }
        }
    }

    private fun tryInit(): Boolean = runCatching { AppGraph.init(applicationContext) }
        .onFailure { DiagnosticsLog.add("init: ${it.message ?: it::class.simpleName}") }
        .isSuccess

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

/** Локализованный экран восстановления, пока граф зависимостей не готов. */
@Suppress("FunctionNaming")
@androidx.compose.runtime.Composable
internal fun StartupRecoveryScreen(onRetry: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.startup_recovery_title),
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(R.string.startup_recovery_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 12.dp, bottom = 20.dp),
            )
            Button(onClick = onRetry) {
                Text(stringResource(R.string.action_retry))
            }
        }
    }
}
