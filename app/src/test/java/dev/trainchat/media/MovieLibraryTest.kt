package dev.trainchat.media

import android.net.Uri
import dev.trainchat.proto.MediaInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
