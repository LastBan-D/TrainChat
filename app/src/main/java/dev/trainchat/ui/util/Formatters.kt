package dev.trainchat.ui.util

import android.content.res.Resources
import dev.trainchat.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun formatFileSize(resources: Resources, bytes: Long?): String? {
    if (bytes == null || bytes < 0) return null
    return when {
        bytes < 1_000L -> resources.getString(R.string.format_bytes, bytes)
        bytes >= 999_500_000L -> resources.getString(R.string.format_gigabytes, bytes / 1_000_000_000.0)
        bytes >= 1_000_000L -> resources.getString(R.string.format_megabytes, bytes / 1_000_000.0)
        else -> resources.getString(R.string.format_kilobytes, bytes / 1_000)
    }
}

fun formatDuration(ms: Long?, locale: Locale = Locale.ROOT): String? {
    if (ms == null || ms <= 0) return null
    return formatPosition(ms, locale)
}

fun formatPosition(ms: Long, locale: Locale = Locale.ROOT): String {
    val total = (ms.coerceAtLeast(0)) / 1_000
    val hours = total / 3_600
    val minutes = (total % 3_600) / 60
    val seconds = total % 60
    return if (hours > 0) {
        String.format(locale, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(locale, "%d:%02d", minutes, seconds)
    }
}

fun formatRelativeTime(resources: Resources, epochMillis: Long): String {
    val delta = System.currentTimeMillis() - epochMillis
    return when {
        delta < 60_000L -> resources.getString(R.string.format_just_now)
        delta < 3_600_000L -> resources.getString(R.string.format_minutes_ago, delta / 60_000L)
        delta < 86_400_000L -> resources.getString(R.string.format_hours_ago, delta / 3_600_000L)
        delta < 7L * 86_400_000L -> resources.getString(R.string.format_days_ago, delta / 86_400_000L)
        else -> SimpleDateFormat("d MMM yyyy", resources.configuration.locales[0]).format(Date(epochMillis))
    }
}
