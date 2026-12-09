package dev.trainchat.notify

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.trainchat.di.AppGraph

/**
 * Кнопка «Отключиться» в постоянном уведомлении. Работает и у ведущего,
 * и у гостя: closeRoom отправляет собеседнику Bye, поэтому сессия
 * завершается с обеих сторон, а приложение возвращается в спящий режим.
 */
class SessionActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DISCONNECT) return

        // После смерти процесса AppGraph ещё не создан — поднимаем.
        if (!AppGraph.isInitialized) {
            AppGraph.init(context.applicationContext)
        }
        AppGraph.disconnectFromNotification()
    }

    companion object {
        const val ACTION_DISCONNECT = "dev.trainchat.action.DISCONNECT"
    }
}
