package dev.trainchat.media

import dev.trainchat.proto.MediaInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MovieMatchTest {

    private val old = LibraryMovie(
        uri = "content://videos/old",
        name = "TrainChatTest.mp4",
        durationMs = 60_000L,
        sizeBytes = 1_000_000L,
        sha256 = "aaa",
    )
    private val fresh = LibraryMovie(
        uri = "content://videos/fresh",
        name = "DupOne.mp4",
        durationMs = 60_000L,
        sizeBytes = 1_000_000L,
        sha256 = "bbb",
    )

    @Test
    fun `matches peer movie by sha256`() {
        val target = autoMatchMovie(
            movies = listOf(old, fresh),
            remote = MediaInfo(name = "TrainChatTest.mp4", sha256 = "aaa"),
            localSelection = null,
        )

        assertEquals(old, target)
    }

    @Test
    fun `matches by size and duration while sha is not computed`() {
        val target = autoMatchMovie(
            movies = listOf(old),
            remote = MediaInfo(name = "other.mp4", sizeBytes = 1_000_000L, durationMs = 60_000L),
            localSelection = null,
        )

        assertEquals(old, target)
    }

    @Test
    fun `does not override a movie the user just picked`() {
        // Регрессия: при открытии нового фильма список библиотеки
        // пересортировывается, эффект автоподбора запускается снова и
        // возвращал фильм собеседника — вместо нового открывался старый.
        val target = autoMatchMovie(
            movies = listOf(old, fresh),
            remote = MediaInfo(name = "TrainChatTest.mp4", sha256 = "aaa"),
            localSelection = fresh.uri,
        )

        assertNull(target)
    }

    @Test
    fun `returns null when peer movie is absent locally`() {
        val target = autoMatchMovie(
            movies = listOf(old),
            remote = MediaInfo(name = "unknown.mp4", sha256 = "zzz"),
            localSelection = null,
        )

        assertNull(target)
    }

    @Test
    fun `returns null without peer media`() {
        assertNull(autoMatchMovie(listOf(old), remote = null, localSelection = null))
    }

    @Test
    fun `known different sha does not fall back to matching size and duration`() {
        assertNull(
            autoMatchMovie(
                movies = listOf(old),
                remote = MediaInfo(name = "other.mp4", sizeBytes = 1_000_000L, durationMs = 60_000L, sha256 = "zzz"),
                localSelection = null,
            ),
        )
    }

    @Test
    fun `access lost entries are excluded from auto match`() {
        val lost = old.copy(accessLost = true)
        assertNull(
            autoMatchMovie(
                movies = listOf(lost),
                remote = MediaInfo(name = "TrainChatTest.mp4", sha256 = "aaa"),
                localSelection = null,
            ),
        )
    }
}
