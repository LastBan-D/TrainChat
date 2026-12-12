package dev.trainchat.ui.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatFileSize(bytes: Long?): String? {
    if (bytes == null || bytes < 0) return null
    return when {
        bytes >= 1_000_000_000L -> String.format(Locale.getDefault(), "%.1f ГБ", bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> String.format(Locale.getDefault(), "%.0f МБ", bytes / 1_000_000.0)
        else -> "${bytes / 1_000} КБ"
    }
}

fun formatDuration(ms: Long?): String? {
    if (ms == null || ms <= 0) return null
    val total = ms / 1_000
    val hours = total / 3_600
    val minutes = (total % 3_600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
    }
}

fun formatPosition(ms: Long): String {
    val total = (ms.coerceAtLeast(0)) / 1_000
    val hours = total / 3_600
    val minutes = (total % 3_600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(Locale.getDefault(), "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.getDefault(), "%d:%02d", minutes, seconds)
    }
}

/**
 * Русское склонение по числу: `pluralRu(5, "сеанс", "сеанса", "сеансов")`
 * → `"сеансов"`. Учитывает исключения 11–14.
 */
fun pluralRu(count: Int, one: String, few: String, many: String): String {
    val n = kotlin.math.abs(count)
    val mod100 = n % 100
    val mod10 = n % 10
    return when {
        mod100 in 11..14 -> many
        mod10 == 1 -> one
        mod10 in 2..4 -> few
        else -> many
    }
}

fun formatRelativeTime(epochMillis: Long): String {
    val delta = System.currentTimeMillis() - epochMillis
    return when {
        delta < 60_000L -> "только что"
        delta < 3_600_000L -> "${delta / 60_000L} мин назад"
        delta < 86_400_000L -> "${delta / 3_600_000L} ч назад"
        delta < 7L * 86_400_000L -> "${delta / 86_400_000L} дн назад"
        else -> SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(epochMillis))
    }
}
