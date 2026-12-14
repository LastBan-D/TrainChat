package dev.trainchat.di

import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundPausePolicyTest {

    @Test
    fun `stop pauses when setting is enabled and player exists`() {
        assertEquals(
            BackgroundPauseAction.PAUSE,
            decideBackgroundPause(AppLifecycleEvent.STOP, settingEnabled = true, hasPlayer = true),
        )
    }

    @Test
    fun `stop does nothing when setting is disabled`() {
        assertEquals(
            BackgroundPauseAction.NONE,
            decideBackgroundPause(AppLifecycleEvent.STOP, settingEnabled = false, hasPlayer = true),
        )
    }

    @Test
    fun `stop does nothing without a player`() {
        assertEquals(
            BackgroundPauseAction.NONE,
            decideBackgroundPause(AppLifecycleEvent.STOP, settingEnabled = true, hasPlayer = false),
        )
    }

    @Test
    fun `start always resets background pause`() {
        assertEquals(
            BackgroundPauseAction.RESET,
            decideBackgroundPause(AppLifecycleEvent.START, settingEnabled = false, hasPlayer = false),
        )
        assertEquals(
            BackgroundPauseAction.RESET,
            decideBackgroundPause(AppLifecycleEvent.START, settingEnabled = true, hasPlayer = true),
        )
    }
}
