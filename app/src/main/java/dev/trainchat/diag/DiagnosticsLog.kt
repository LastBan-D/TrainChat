package dev.trainchat.diag

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Кольцевой журнал событий соединения.
 *
 * Нужен, чтобы с телефона можно было прислать не «не работает», а конкретную
 * последовательность шагов: что нашлось, куда подключились, где упало.
 */
object DiagnosticsLog {

    private const val MAX_LINES = 200

    private val lines = ArrayDeque<String>()
    private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    @Synchronized
    fun add(message: String) {
        lines.addLast("${formatter.format(Date())}  $message")
        while (lines.size > MAX_LINES) lines.removeFirst()
        _entries.value = lines.toList()
    }

    @Synchronized
    fun clear() {
        lines.clear()
        _entries.value = emptyList()
    }

    fun asText(): String = entries.value.joinToString("\n")
}
