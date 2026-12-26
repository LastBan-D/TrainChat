package dev.trainchat.di

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackProgressTest {
    @Test
    fun `save every ten seconds during playback until player detaches`() = runTest {
        var playing = true
        var saves = 0
        val job = launch { savePlaybackProgressWhileActive({ playing }) { saves++ } }
        advanceTimeBy(10_000)
        assertEquals(0, saves)
        runCurrent()
        assertEquals(1, saves)
        playing = false
        advanceTimeBy(20_001)
        assertEquals(1, saves)
        playing = true
        advanceTimeBy(10_000)
        assertEquals(2, saves)
        job.cancel()
        advanceTimeBy(20_000)
        assertEquals(2, saves)
    }
}
