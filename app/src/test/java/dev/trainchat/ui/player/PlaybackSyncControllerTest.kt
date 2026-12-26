package dev.trainchat.ui.player

import dev.trainchat.proto.PlaybackAction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackSyncControllerTest {

    @Test
    fun `pause hold is armed before a suspended send completes`() = runTest {
        val sent = mutableListOf<Pair<PlaybackAction, Long>>()
        val sentResult = CompletableDeferred<Boolean>()
        var noteCalls = 0
        var holdCalls = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { action, position ->
                sent += action to position
                sentResult.await()
            },
            noteLocalChange = { noteCalls += 1 },
            holdLocalPause = { holdCalls += 1 },
            clearLocalPause = { holdCalls -= 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
            mediaAllowed = true,
            positionMs = { 1_234L },
        )
        assertEquals(1, noteCalls)
        assertEquals("hold must already be active before sending", 1, holdCalls)
        runCurrent()

        assertEquals(listOf(PlaybackAction.PAUSE to 1_234L), sent)
        assertEquals(1, holdCalls)
        sentResult.complete(true)
        runCurrent()
        assertEquals(1, holdCalls)
    }

    @Test
    fun `disallowed media context neither sends nor arms local pause hold`() = runTest {
        val sent = mutableListOf<PlaybackAction>()
        var noteCalls = 0
        var holdCalls = 0
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { action, _ -> sent.add(action) },
            noteLocalChange = { noteCalls += 1 },
            holdLocalPause = { holdCalls += 1 },
            clearLocalPause = { holdCalls -= 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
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
            clearLocalPause = { holdCalls -= 1 },
        )

        dispatcher.dispatch(
            playWhenReady = false,
            mediaAllowed = true,
            positionMs = { 500L },
        )
        runCurrent()

        assertEquals(1, attempts)
        assertEquals(0, holdCalls)
    }

    @Test
    fun `failure of an earlier pause does not release a newer hold`() = runTest {
        val firstResult = CompletableDeferred<Boolean>()
        var attempts = 0
        var held = false
        val dispatcher = GuestLocalPauseDispatcher(
            scope = backgroundScope,
            send = { _, _ ->
                attempts += 1
                if (attempts == 1) firstResult.await() else true
            },
            noteLocalChange = {},
            holdLocalPause = { held = true },
            clearLocalPause = { held = false },
        )

        dispatcher.dispatch(playWhenReady = false, mediaAllowed = true, positionMs = { 1_000L })
        runCurrent()
        dispatcher.dispatch(playWhenReady = false, mediaAllowed = true, positionMs = { 2_000L })
        runCurrent()
        firstResult.complete(false)
        runCurrent()

        assertEquals(2, attempts)
        assertTrue("the newer successful pause must stay held", held)
    }
}
