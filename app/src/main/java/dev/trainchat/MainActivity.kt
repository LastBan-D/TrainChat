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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.ui.AppNavHost
import dev.trainchat.ui.theme.TrainChatTheme
import dev.trainchat.ui.util.retrySensitiveClipboardCleanup
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var started by mutableStateOf<Boolean?>(null)
    private var openChatConsumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Same policy as in Application: init failure does not crash the screen,
        // retry on the next entry repeats the attempt.
        startGraph()
        openChatConsumed = savedInstanceState?.getBoolean(KEY_OPEN_CHAT_CONSUMED, false) ?: false
        handleIntent(intent)
        enableEdgeToEdge()

        setContent {
            TrainChatTheme {
                if (started == false) {
                    StartupRecoveryScreen(
                        onRetry = {
                            startGraph()
                        },
                    )
                } else if (started == true) {
                    AppNavHost()
                }
            }
        }
    }

    private fun startGraph() {
        started = null
        lifecycleScope.launch {
            val ready = (application as? TrainChatApplication)?.ensureStarted() ?: tryInit()
            started = ready
            if (ready && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                AppGraph.setAppVisible(true)
                AppGraph.refreshSessionNotification()
            }
        }
    }

    private fun tryInit(): Boolean = runCatching { AppGraph.init(applicationContext) }
        .onFailure { DiagnosticsLog.add("init: ${it.message ?: it::class.simpleName}") }
        .isSuccess

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // A new notification tap is a fresh one-shot request.
        openChatConsumed = false
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(KEY_OPEN_CHAT_CONSUMED, openChatConsumed)
        super.onSaveInstanceState(outState)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_OPEN_CHAT, false) == true) {
            // The extra is consumed once and the consumed flag is saved so a
            // recreated task after process death does not reopen Chat again.
            intent.removeExtra(EXTRA_OPEN_CHAT)
            if (!openChatConsumed) {
                openChatConsumed = true
                AppGraph.requestOpenChat()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AppGraph.setAppVisible(true)
        AppGraph.refreshSessionNotification()
    }

    override fun onPause() {
        AppGraph.setAppVisible(false)
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) retrySensitiveClipboardCleanup()
    }

    companion object {
        const val EXTRA_OPEN_CHAT = "open_chat"
        private const val KEY_OPEN_CHAT_CONSUMED = "open_chat_consumed"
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
