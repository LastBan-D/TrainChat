package dev.trainchat.media

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteControlGuardTest {

    @After
    fun tearDown() = RemoteControlGuard.clear()

    @Test
    fun `echo of remote seek is suppressed but user seek is not`() {
        RemoteControlGuard.markRemoteChange(10_000)

        assertTrue(RemoteControlGuard.shouldSuppress(10_050))
        assertFalse(
            "перемотка пользователя в другую позицию не должна теряться",
            RemoteControlGuard.shouldSuppress(30_000),
        )
    }

    @Test
    fun `suppression expires`() {
        RemoteControlGuard.markRemoteChange(10_000)
        Thread.sleep(900)

        assertFalse(RemoteControlGuard.shouldSuppress(10_000))
    }

    @Test
    fun `clear removes suppression immediately`() {
        RemoteControlGuard.markRemoteChange(10_000)
        RemoteControlGuard.clear()

        assertFalse(RemoteControlGuard.shouldSuppress(10_000))
    }
}
