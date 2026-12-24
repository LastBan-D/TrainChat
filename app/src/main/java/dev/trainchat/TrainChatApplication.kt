package dev.trainchat

import android.app.Application
import dev.trainchat.di.AppGraph
import dev.trainchat.diag.DiagnosticsLog

/** Инициализирует единственный composition root для Activity и receivers. */
class TrainChatApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Временный сбой Keystore/записи настроек не должен завершать процесс:
        // initialized в графе выставляется только после успешного старта,
        // поэтому следующий init (Activity/перезапуск) повторит попытку.
        runCatching { AppGraph.init(this) }
            .onFailure { DiagnosticsLog.add("init: ${it.message ?: it::class.simpleName}") }
    }
}
