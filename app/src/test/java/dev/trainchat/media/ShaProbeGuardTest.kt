package dev.trainchat.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Повторный запуск SHA для того же URI не должен стартовать второй расчёт. */
class ShaProbeGuardTest {

    @Test
    fun secondStartForSameUriIsRejected() {
        val guard = ShaProbeGuard()

        assertTrue(guard.tryStart("content://film/a"))
        assertFalse(guard.tryStart("content://film/a"))
        assertTrue(guard.isActive("content://film/a"))
    }

    @Test
    fun differentUrisRunInParallel() {
        val guard = ShaProbeGuard()

        assertTrue(guard.tryStart("content://film/a"))
        assertTrue(guard.tryStart("content://film/b"))
        assertTrue(guard.isActive("content://film/a"))
        assertTrue(guard.isActive("content://film/b"))
    }

    @Test
    fun finishAllowsRetry() {
        val guard = ShaProbeGuard()
        assertTrue(guard.tryStart("content://film/a"))

        guard.finish("content://film/a")

        assertFalse(guard.isActive("content://film/a"))
        assertTrue(guard.tryStart("content://film/a"))
    }

    @Test
    fun finishOfUnknownUriIsNoOp() {
        val guard = ShaProbeGuard()

        guard.finish("content://film/unknown")

        assertFalse(guard.isActive("content://film/unknown"))
    }
}
