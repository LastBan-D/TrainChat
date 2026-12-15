package dev.trainchat.chat

import dev.trainchat.model.ChatMessage
import kotlinx.coroutines.CancellationException

/** Результат чтения истории с защитой от перезаписи при ошибке/новой схеме. */
sealed interface HistoryLoad {
    data class Loaded(val messages: List<ChatMessage>, val migrationPending: Boolean = false) : HistoryLoad
    data object Empty : HistoryLoad
    data object Error : HistoryLoad
    data class Unsupported(val schemaVersion: Int) : HistoryLoad
}

/** Порт доменного слоя; файловая реализация находится в `data`. */
interface MessageStore {
    fun load(roomId: String): List<ChatMessage>

    fun loadOutcome(roomId: String): HistoryLoad = try {
        val messages = load(roomId)
        if (messages.isEmpty()) HistoryLoad.Empty else HistoryLoad.Loaded(messages)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        HistoryLoad.Error
    }

    fun save(roomId: String, messages: List<ChatMessage>): Boolean
    fun clear(): Boolean
}
