package dev.trainchat.ui.util

import org.junit.Assert.assertEquals
import org.junit.Test

class FormattersTest {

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
    }
}
