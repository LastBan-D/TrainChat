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
        // Дешёвый no-op для чужого action: граф не поднимаем.
        if (intent.action != ACTION_DISCONNECT) return

        // После смерти процесса AppGraph ещё не создан — поднимаем.
        if (!AppGraph.isInitialized) {
            AppGraph.init(context.applicationContext)
        }
        handleSessionAction(intent.action) {
            AppGraph.disconnectFromNotification()
        }
    }

    companion object {
        const val ACTION_DISCONNECT = "dev.trainchat.action.DISCONNECT"
    }
}

/**
 * Чистое решение для теста: true — действие наше, колбэк вызван ровно раз.
 * Сам `AppGraph` сюда не тянуть, чтобы unit-тест не поднимал весь граф.
 *
 * Дубль проверки (здесь и в `onReceive`) оставлен сознательно: в receiver
 * это дешёвый gate до инициализации графа, а здесь — защита прямых
 * вызывающих и тестов.
 */
fun handleSessionAction(action: String?, disconnect: () -> Unit): Boolean {
    if (action != SessionActionReceiver.ACTION_DISCONNECT) return false
    disconnect()
    return true
}
