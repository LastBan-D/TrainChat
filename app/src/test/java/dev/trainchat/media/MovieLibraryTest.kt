package dev.trainchat.media

import android.net.Uri
import dev.trainchat.proto.MediaInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Поколение выбора защищает от перетирания, но повторный тап по тому же
 * фильму в библиотеке не должен отменять идущий SHA-256.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MovieLibraryTest {

    private val first = Uri.parse("content://film/first")
    private val second = Uri.parse("content://film/second")

    @After
    fun reset() {
        MovieLibrary.clear()
    }

    @Test
    fun sameUriSelectionKeepsGeneration() {
        MovieLibrary.select(first, "Первый")
        val generation = MovieLibrary.generation.value

        MovieLibrary.select(first, "Первый", MediaInfo(name = "Первый"))

        assertEquals(
            "Повторный выбор того же URI не должен отменять идущий хеш",
            generation,
            MovieLibrary.generation.value,
        )
    }

    @Test
    fun anotherUriBumpsGeneration() {
        MovieLibrary.select(first, "Первый")
        val generation = MovieLibrary.generation.value

        MovieLibrary.select(second, "Второй")

        assertEquals(generation + 1, MovieLibrary.generation.value)
    }

    @Test
    fun selectionResetsProbing() {
        MovieLibrary.setProbing(true)
        assertTrue(MovieLibrary.probing.value)

        MovieLibrary.select(first, "Первый")

        assertFalse("Новый выбор не должен оставлять индикатор прошлой пробы", MovieLibrary.probing.value)
    }

    @Test
    fun reselectSameUriWithFailedProbeKeepsName() {
        MovieLibrary.select(first, "Первый", MediaInfo(name = "Первый"))

        // Повторный picker того же файла, у которого probe не удался.
        MovieLibrary.select(first, null, null)

        assertEquals("Неудачный probe не должен затирать известное имя", "Первый", MovieLibrary.name.value)
        assertNotNull("Неудачный probe не должен затирать известные параметры", MovieLibrary.info.value)
    }

    @Test
    fun updateWithNullKeepsKnownValues() {
        MovieLibrary.select(first, "Первый", MediaInfo(name = "Первый"))

        MovieLibrary.update(name = null, info = null)

        assertEquals("null в update — это «нет ответа», а не «значения нет»", "Первый", MovieLibrary.name.value)
        assertNotNull(MovieLibrary.info.value)
    }

    @Test
    fun anotherUriClearsPreviousName() {
        MovieLibrary.select(first, "Первый")

        MovieLibrary.select(second, null)

        assertNull("Имя прежнего фильма не должно показываться у нового", MovieLibrary.name.value)
        assertNull("Параметры прежнего фильма не должны достаться новому", MovieLibrary.info.value)
    }

    @Test
    fun setInfoWithNullKeepsKnownValues() {
        MovieLibrary.select(first, "Первый", MediaInfo(name = "Первый", sizeBytes = 42L))

        // Так делает selectPickedMovie, когда повторный probe того же файла
        // не дал метаданных: параметры уже известного фильма должны выжить.
        MovieLibrary.setInfo(null)

        assertNotNull("setInfo(null) — «ответа нет», а не сброс параметров", MovieLibrary.info.value)
        assertEquals(42L, MovieLibrary.info.value?.sizeBytes)
    }
}
