package dev.trainchat.ui.screens

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatDateTest {
    @Test
    fun `chat date labels use calendar days across midnight`() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = calendar(utc, 2026, Calendar.JANUARY, 2, 0, 1)

        assertEquals(ChatRelativeDay.Today, chatRelativeDay(calendar(utc, 2026, Calendar.JANUARY, 2, 0, 0), now, utc))
        assertEquals(ChatRelativeDay.Yesterday, chatRelativeDay(calendar(utc, 2026, Calendar.JANUARY, 1, 23, 59), now, utc))
        assertEquals(ChatRelativeDay.Other, chatRelativeDay(calendar(utc, 2025, Calendar.DECEMBER, 31, 23, 59), now, utc))
    }

    @Test
    fun `chat date labels do not treat a 25 hour day as today`() {
        val newYork = TimeZone.getTimeZone("America/New_York")
        val previousDay = calendar(newYork, 2026, Calendar.NOVEMBER, 1, 23, 30)
        val now = calendar(newYork, 2026, Calendar.NOVEMBER, 2, 23, 30)

        assertEquals(ChatRelativeDay.Yesterday, chatRelativeDay(previousDay, now, newYork))
    }

    private fun calendar(
        zone: TimeZone,
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
    ): Long = Calendar.getInstance(zone).apply {
        clear()
        set(year, month, day, hour, minute, 0)
    }.timeInMillis
}
