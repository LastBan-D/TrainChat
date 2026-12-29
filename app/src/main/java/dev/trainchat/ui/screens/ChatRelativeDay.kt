package dev.trainchat.ui.screens

import java.util.Calendar
import java.util.TimeZone

internal enum class ChatRelativeDay { Today, Yesterday, Other }

internal fun chatRelativeDay(
    timestampMillis: Long,
    nowMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
): ChatRelativeDay {
    val messageDay = Calendar.getInstance(timeZone).apply { timeInMillis = timestampMillis }
    val today = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
    if (sameCalendarDay(messageDay, today)) return ChatRelativeDay.Today
    today.add(Calendar.DAY_OF_YEAR, -1)
    if (sameCalendarDay(messageDay, today)) return ChatRelativeDay.Yesterday
    return ChatRelativeDay.Other
}

internal fun sameChatDay(
    firstMillis: Long,
    secondMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
): Boolean = sameCalendarDay(
    Calendar.getInstance(timeZone).apply { timeInMillis = firstMillis },
    Calendar.getInstance(timeZone).apply { timeInMillis = secondMillis },
)

private fun sameCalendarDay(
    first: Calendar,
    second: Calendar,
): Boolean = first.get(Calendar.ERA) == second.get(Calendar.ERA) &&
    first.get(Calendar.YEAR) == second.get(Calendar.YEAR) &&
    first.get(Calendar.DAY_OF_YEAR) == second.get(Calendar.DAY_OF_YEAR)
