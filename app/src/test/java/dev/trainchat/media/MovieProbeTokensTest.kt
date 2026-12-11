package dev.trainchat.media

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Токены per-URI: A → B → возврат к A через библиотеку не отменяет SHA A,
 * а повторный picker A — отменяет.
 */
class MovieProbeTokensTest {

    @Test
    fun returningToEarlierUriKeepsItsProbeCurrent() {
        val tokens = MovieProbeTokens()
        val probeA = tokens.next("content://film/a")
        val probeB = tokens.next("content://film/b")

        assertTrue(tokens.isCurrent("content://film/a", probeA))
        assertTrue(tokens.isCurrent("content://film/b", probeB))
    }

    @Test
    fun repeatedPickerForSameUriInvalidatesOldProbe() {
        val tokens = MovieProbeTokens()
        val oldProbe = tokens.next("content://film/a")
        val newProbe = tokens.next("content://film/a")

        assertFalse(tokens.isCurrent("content://film/a", oldProbe))
        assertTrue(tokens.isCurrent("content://film/a", newProbe))
    }

    @Test
    fun finishingProbeFreesUriWithoutTokenReuse() {
        val tokens = MovieProbeTokens()
        val first = tokens.next("content://film/a")
        tokens.finish("content://film/a", first)

        assertFalse(tokens.isCurrent("content://film/a", first))

        val second = tokens.next("content://film/a")
        assertTrue(second > first)
        assertTrue(tokens.isCurrent("content://film/a", second))
    }

    @Test
    fun oldFinishDoesNotRemoveNewProbe() {
        val tokens = MovieProbeTokens()
        val old = tokens.next("content://film/a")
        val new = tokens.next("content://film/a")

        tokens.finish("content://film/a", old)

        assertFalse(tokens.isCurrent("content://film/a", old))
        assertTrue(tokens.isCurrent("content://film/a", new))
    }
}
