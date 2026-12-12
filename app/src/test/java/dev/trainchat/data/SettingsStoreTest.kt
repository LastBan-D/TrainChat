package dev.trainchat.data

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreTest {

    @Before
    fun setUp() {
        SettingsStore.init(ApplicationProvider.getApplicationContext())
    }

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

    @Test
    fun `install device id is stable across calls`() {
        val first = SettingsStore.installDeviceId()
        val second = SettingsStore.installDeviceId()

        assertTrue("id не должен быть пустым", first.isNotBlank())
        assertEquals(
            "после перезапуска процесса id должен совпадать, иначе собеседник " +
                "считает устройство новым и отвергает правки старых сообщений",
            first,
            second,
        )
    }

    @Test
    fun `install token is stable and long enough for reconnection`() {
        val first = SettingsStore.installToken()
        val second = SettingsStore.installToken()

        assertTrue("токен должен быть не короче 32 символов", first.length >= 32)
        assertEquals(first, second)
    }

    @Test
    fun `audio offset survives a store re-read`() {
        SettingsStore.audioOffsetMs = 120L
        assertEquals(120L, SettingsStore.audioOffsetMs)
        SettingsStore.audioOffsetMs = 0L
        assertEquals(0L, SettingsStore.audioOffsetMs)
    }
}
