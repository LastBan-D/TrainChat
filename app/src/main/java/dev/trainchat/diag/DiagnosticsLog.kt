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
    private val ipv4Address = Regex("(?<![A-Za-z0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![A-Za-z0-9])")

    // IPv6 проверяется раньше MAC: иначе шесть групп вида aa:bb:cc:dd:ee:ff
    // внутри IPv6 были бы приняты за MAC и от адреса остался бы префикс.
    // Квадратные скобки и zone id входят в совпадение, чтобы не оставлять
    // имя интерфейса или обрамление рядом с [IP].
    private val ipv6Address = Regex(
        """(?i)(?<![0-9a-f:\[])(?:\[)?""" +
            """(?:""" +
            """(?:[0-9a-f]{1,4}:){7}[0-9a-f]{1,4}|""" +
            """(?:[0-9a-f]{1,4}:){1,7}:|""" +
            """(?:[0-9a-f]{1,4}:){1,6}:[0-9a-f]{1,4}|""" +
            """(?:[0-9a-f]{1,4}:){1,5}(?::[0-9a-f]{1,4}){1,2}|""" +
            """(?:[0-9a-f]{1,4}:){1,4}(?::[0-9a-f]{1,4}){1,3}|""" +
            """(?:[0-9a-f]{1,4}:){1,3}(?::[0-9a-f]{1,4}){1,4}|""" +
            """(?:[0-9a-f]{1,4}:){1,2}(?::[0-9a-f]{1,4}){1,5}|""" +
            """[0-9a-f]{1,4}:(?:(?::[0-9a-f]{1,4}){1,6})|""" +
            """:(?:(?::[0-9a-f]{1,4}){1,7}|:)|""" +
            """(?:[0-9a-f]{1,4}:){6}(?:[0-9]{1,3}\.){3}[0-9]{1,3}|""" +
            """::(?:ffff(?::0{1,4})?:)?(?:[0-9a-f]{1,4}:){0,4}(?:[0-9]{1,3}\.){3}[0-9]{1,3}|""" +
            """(?:[0-9a-f]{1,4}:){1,4}:(?:[0-9]{1,3}\.){3}[0-9]{1,3}""" +
            """)""" +
            """(?:\])?(?:%[0-9a-zA-Z._-]+)?(?![0-9a-f:])""",
    )
    private val hardwareAddress = Regex("(?i)(?<![0-9a-f:])(?:[0-9a-f]{2}:){5}[0-9a-f]{2}(?![0-9a-f:])")
    private val labeledPrivateValue = Regex(
        """(?i)\b(ssid|network|interface|peer|host|device|name)(\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;]+)""",
    )

    private val _entries = MutableStateFlow<List<String>>(emptyList())
    val entries: StateFlow<List<String>> = _entries.asStateFlow()

    @Synchronized
    fun add(message: String) {
        val safeMessage = message
            .replace(ipv6Address, "[IP]")
            .replace(hardwareAddress, "[MAC]")
            .replace(ipv4Address, "[IP]")
            .replace(labeledPrivateValue, "$1$2[скрыто]")
        formatter.timeZone = java.util.TimeZone.getDefault()
        lines.addLast("${formatter.format(Date())}  $safeMessage")
        while (lines.size > MAX_LINES) lines.removeFirst()
        _entries.value = lines.toList()
    }

    /** Add failure context without copying exception text, which may contain private data. */
    fun addFailure(context: String, error: Throwable) {
        add("$context (${error.javaClass.simpleName})")
    }

    @Synchronized
    fun clear() {
        lines.clear()
        _entries.value = emptyList()
    }

    fun asText(): String = entries.value.joinToString("\n")
}
