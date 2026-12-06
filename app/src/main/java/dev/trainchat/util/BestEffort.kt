package dev.trainchat.util

import kotlinx.coroutines.CancellationException

/**
 * Выполняет действие, игнорируя любые ошибки, кроме отмены корутины.
 *
 * Замена `runCatching { ... }` в местах «best effort»: отмена должна
 * пробрасываться, иначе корутину невозможно остановить.
 */
suspend fun bestEffort(block: suspend () -> Unit) {
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        // намеренно игнорируем: это фоновые подтверждения и служебные отправки
    }
}
