package dev.trainchat.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsStoreTest {

    @Test
    fun `re-picking the same movie keeps its name`() {
        assertFalse(shouldClearMovieName("content://movie/1", "content://movie/1"))
    }

    @Test
    fun `picking another movie clears the previous name`() {
        assertTrue(shouldClearMovieName("content://movie/1", "content://movie/2"))
    }

    @Test
    fun `first pick has no name to keep or clear`() {
        assertTrue(shouldClearMovieName(null, "content://movie/1"))
    }
}
