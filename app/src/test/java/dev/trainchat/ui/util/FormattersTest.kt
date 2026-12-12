package dev.trainchat.ui.util

import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FormattersTest {

    private lateinit var previousLocale: Locale

    @Before
    fun pinLocale() {
        // Размеры и длительности форматируются через String.format с локалью
        // по умолчанию (десятичный разделитель «.»/«,»): фиксируем US, чтобы
        // ожидания в тестах не зависели от локали машины.
        previousLocale = Locale.getDefault()
        Locale.setDefault(Locale.US)
    }

    @After
    fun restoreLocale() {
        Locale.setDefault(previousLocale)
    }

    @Test
    fun `formatFileSize returns null for missing and negative values`() {
        assertNull(formatFileSize(null))
        // Отрицательный размер — битые данные, показывать нечего.
        assertNull(formatFileSize(-1L))
        assertNull(formatFileSize(-1_000_000L))
    }

    @Test
    fun `formatFileSize picks unit by magnitude`() {
        assertEquals("0 КБ", formatFileSize(0L))
        // До 1 КБ — целочисленное деление, поэтому 999 байт не округляется вверх.
        assertEquals("0 КБ", formatFileSize(999L))
        assertEquals("1 КБ", formatFileSize(1_000L))
        assertEquals("999 КБ", formatFileSize(999_999L))
        assertEquals("1 МБ", formatFileSize(1_000_000L))
        // %.0f округляет 1.5 вверх до 2.
        assertEquals("2 МБ", formatFileSize(1_500_000L))
        // ГБ — единственная ветка с десятичным разделителем.
        assertEquals("1.0 ГБ", formatFileSize(1_000_000_000L))
    }

    @Test
    fun `formatDuration returns null for missing and non-positive values`() {
        assertNull(formatDuration(null))
        assertNull(formatDuration(0L))
        assertNull(formatDuration(-1L))
        assertNull(formatDuration(-3_600_000L))
    }

    @Test
    fun `formatDuration formats seconds and minutes without hours`() {
        assertEquals("0:01", formatDuration(1_000L))
        assertEquals("0:05", formatDuration(5_000L))
        assertEquals("0:59", formatDuration(59_999L))
        assertEquals("1:05", formatDuration(65_000L))
        assertEquals("2:03", formatDuration(123_000L))
        // Ровно 60 минут переходит в ветку с часами: 1:00:00.
        assertEquals("1:00:00", formatDuration(3_600_000L))
    }

    @Test
    fun `formatDuration formats hours when present`() {
        assertEquals("1:01:01", formatDuration(3_661_000L))
        assertEquals("1:02:03", formatDuration(3_723_000L))
        assertEquals("10:00:00", formatDuration(36_000_000L))
    }

    @Test
    fun `formatPosition clamps negative input to zero`() {
        assertEquals("0:00", formatPosition(-1L))
        assertEquals("0:00", formatPosition(-60_000L))
        assertEquals("0:00", formatPosition(-3_600_000L))
    }

    @Test
    fun `formatPosition formats seconds minutes and hours`() {
        assertEquals("0:00", formatPosition(0L))
        assertEquals("0:07", formatPosition(7_000L))
        assertEquals("1:05", formatPosition(65_000L))
        assertEquals("1:01:01", formatPosition(3_661_000L))
    }

    @Test
    fun `formatRelativeTime says just now for fresh and future timestamps`() {
        // Функция опирается на System.currentTimeMillis(): выравниваем опору
        // относительно текущего момента, дельта всегда меньше минуты.
        assertEquals("только что", formatRelativeTime(System.currentTimeMillis() - 1_000L))
        // Расхождение часов вперёд (отрицательная дельта) тоже не «назад».
        assertEquals("только что", formatRelativeTime(System.currentTimeMillis() + 60_000L))
    }

    @Test
    fun `formatRelativeTime buckets minutes hours and days`() {
        val now = System.currentTimeMillis()
        // Округление вниз по делителю: дельта на несколько миллисекунд больше
        // порога не меняет ветку.
        assertEquals("5 мин назад", formatRelativeTime(now - 5 * 60_000L))
        assertEquals("3 ч назад", formatRelativeTime(now - 3 * 3_600_000L))
        assertEquals("2 дн назад", formatRelativeTime(now - 2 * 86_400_000L))
    }

    @Test
    fun `formatRelativeTime falls back to short date for old timestamps`() {
        val formatted = formatRelativeTime(System.currentTimeMillis() - 30 * 86_400_000L)
        // Ветка «d MMM» («12 ноя», «12 Nov») вместо «N дн назад».
        assertFalse(formatted.contains("назад"))
        assertFalse(formatted.contains("только что"))
        assertTrue("ожидали формат «день месяц»: $formatted", Regex("\\d{1,2} \\S+").matches(formatted))
    }

    @Test
    fun `pluralRu uses one form for 1 and 21`() {
        assertEquals("сеанс", pluralRu(1, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанс", pluralRu(21, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанс", pluralRu(101, "сеанс", "сеанса", "сеансов"))
    }

    @Test
    fun `pluralRu uses few form for 2-4 and 22-24`() {
        assertEquals("сеанса", pluralRu(2, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанса", pluralRu(3, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанса", pluralRu(4, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанса", pluralRu(22, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанса", pluralRu(24, "сеанс", "сеанса", "сеансов"))
    }

    @Test
    fun `pluralRu uses many form for 0, 5-20 and 11-14`() {
        assertEquals("сеансов", pluralRu(0, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(5, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(7, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(11, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(12, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(14, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(20, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(111, "сеанс", "сеанса", "сеансов"))
    }

    @Test
    fun `pluralRu handles negative counts by absolute value`() {
        assertEquals("сеанс", pluralRu(-1, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанса", pluralRu(-3, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(-11, "сеанс", "сеанса", "сеансов"))
        // Отрицательные числа склоняются по модулю: -2 → few, -21 → one.
        assertEquals("сеанса", pluralRu(-2, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанс", pluralRu(-21, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(-14, "сеанс", "сеанса", "сеансов"))
    }

    @Test
    fun `pluralRu handles hundreds and their exceptions`() {
        // mod100 = 0 → many, mod100 = 2 → few, mod100 = 14 → many (11-14).
        assertEquals("сеансов", pluralRu(100, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанса", pluralRu(102, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеансов", pluralRu(114, "сеанс", "сеанса", "сеансов"))
        assertEquals("сеанс", pluralRu(121, "сеанс", "сеанса", "сеансов"))
    }
}
