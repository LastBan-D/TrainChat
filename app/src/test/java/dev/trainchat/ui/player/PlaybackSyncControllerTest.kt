package dev.trainchat.ui.player

import dev.trainchat.proto.PlaybackAction
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSyncControllerTest {

    @Test
    fun `audio interruption hold is armed only after pause command is sent`() = runTest {
        val sent = mutableListOf<Pair<PlaybackAction, Long>>()
        var noteCalls = 0
        var holdCalls = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { action, position -> sent += action to position },
            noteLocalChange = { noteCalls += 1 },
            holdLocalPause = { holdCalls += 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
            audioInterruptionPause = true,
            mediaAllowed = true,
            positionMs = { 1_234L },
        )
        assertEquals(1, noteCalls)
        assertEquals("hold must wait for the actual send", 0, holdCalls)
        runCurrent()

        assertEquals(listOf(PlaybackAction.PAUSE to 1_234L), sent)
        assertEquals(1, holdCalls)
    }

    @Test
    fun `disallowed media context neither sends nor arms local pause hold`() = runTest {
        val sent = mutableListOf<PlaybackAction>()
        var noteCalls = 0
        var holdCalls = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { action, _ -> sent += action },
            noteLocalChange = { noteCalls += 1 },
            holdLocalPause = { holdCalls += 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
            audioInterruptionPause = true,
            mediaAllowed = false,
            positionMs = { 1_000L },
        )
        runCurrent()

        assertTrue(sent.isEmpty())
        assertEquals(0, noteCalls)
        assertEquals(0, holdCalls)
    }

    @Test
    fun `failed pause send does not leave local pause hold armed`() = runTest {
        var holdCalls = 0
        var attempts = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { _, _ ->
                attempts += 1
                error("network down")
            },
            noteLocalChange = {},
            holdLocalPause = { holdCalls += 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
            audioInterruptionPause = true,
            mediaAllowed = true,
            positionMs = { 500L },
        )
        runCurrent()

        assertEquals(1, attempts)
        assertEquals(0, holdCalls)
    }

    @Test
    fun `ordinary user pause does not arm audio interruption hold`() = runTest {
        val sent = mutableListOf<PlaybackAction>()
        var holdCalls = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { action, _ -> sent += action },
            noteLocalChange = {},
            holdLocalPause = { holdCalls += 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
            audioInterruptionPause = false,
            mediaAllowed = true,
            positionMs = { 2_000L },
        )
        runCurrent()

        assertEquals(listOf(PlaybackAction.PAUSE), sent)
        assertEquals(0, holdCalls)
    }
}
