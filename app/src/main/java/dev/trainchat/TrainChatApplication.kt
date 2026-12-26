package dev.trainchat

import android.app.Application
import android.content.Context
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TrainChatApplication : Application() {
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val startup = Mutex()

    override fun onCreate() {
        super.onCreate()
        processScope.launch { ensureStarted() }
    }

    // Activity recreation and Application startup may overlap. Only one attempt
    // may create an installation ID, and graph publication stays on Main.
    @Suppress("TooGenericExceptionCaught")
    internal suspend fun ensureStarted(): Boolean = startup.withLock {
        if (AppGraph.isInitialized) return@withLock true
        try {
            prepareSettings(this)
            AppGraph.init(this)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticsLog.add("init: ${error.message ?: error::class.simpleName}")
            false
        }
    }
}

internal suspend fun prepareSettings(context: Context) = withContext(Dispatchers.IO) {
    SettingsStore.init(context)
    // getSharedPreferences alone does not wait for the initial disk read.
    SettingsStore.installDeviceId()
    Unit
}
