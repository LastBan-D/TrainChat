package dev.trainchat.media

import java.util.concurrent.atomic.AtomicLong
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
    fun `echo consumes suppression so following user rewind in window passes`() {
        RemoteControlGuard.markRemoteChange(10_000)

        assertTrue(RemoteControlGuard.shouldSuppress(10_050))
        assertFalse(
            "собственная перемотка рядом с удалённой позицией не должна теряться",
            RemoteControlGuard.shouldSuppress(11_000),
        )
    }

    @Test
    fun `play and seek echoes are suppressed independently`() {
        RemoteControlGuard.markRemoteChange(10_000, kind = RemoteControlGuard.Kind.SEEK)
        RemoteControlGuard.markRemoteChange(10_000, kind = RemoteControlGuard.Kind.PLAY_STATE)

        assertTrue(RemoteControlGuard.shouldSuppress(10_050, kind = RemoteControlGuard.Kind.SEEK))
        assertFalse(RemoteControlGuard.shouldSuppress(11_000, kind = RemoteControlGuard.Kind.SEEK))
        assertTrue(RemoteControlGuard.shouldSuppress(10_050, kind = RemoteControlGuard.Kind.PLAY_STATE))
    }

    @Test
    fun `suppression expires`() {
        val now = AtomicLong(0)
        RemoteControlGuard.nanoTimeProvider = { now.get() }
        RemoteControlGuard.markRemoteChange(10_000)
        now.addAndGet(900_000_000L)

        assertFalse(RemoteControlGuard.shouldSuppress(10_000))
    }

    @Test
    fun `clear removes suppression immediately`() {
        RemoteControlGuard.markRemoteChange(10_000)
        RemoteControlGuard.clear()

        assertFalse(RemoteControlGuard.shouldSuppress(10_000))
    }
}
