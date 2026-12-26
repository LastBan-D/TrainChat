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
class MovieSelectionStoreTest {

    private val first = Uri.parse("content://film/first")
    private val second = Uri.parse("content://film/second")

    @After
    fun reset() {
        MovieSelectionStore.clear()
    }

    @Test
    fun sameUriSelectionKeepsGeneration() {
        MovieSelectionStore.select(first, "Первый")
        val generation = MovieSelectionStore.generation.value

        MovieSelectionStore.select(first, "Первый", MediaInfo(name = "Первый"))

        assertEquals(
            "Повторный выбор того же URI не должен отменять идущий хеш",
            generation,
            MovieSelectionStore.generation.value,
        )
    }

    @Test
    fun anotherUriBumpsGeneration() {
        MovieSelectionStore.select(first, "Первый")
        val generation = MovieSelectionStore.generation.value

        MovieSelectionStore.select(second, "Второй")

        assertEquals(generation + 1, MovieSelectionStore.generation.value)
    }

    @Test
    fun selectionResetsProbing() {
        MovieSelectionStore.setProbing(true)
        assertTrue(MovieSelectionStore.probing.value)

        MovieSelectionStore.select(first, "Первый")

        assertFalse("Новый выбор не должен оставлять индикатор прошлой пробы", MovieSelectionStore.probing.value)
    }

    @Test
    fun reselectSameUriWithFailedProbeKeepsName() {
        MovieSelectionStore.select(first, "Первый", MediaInfo(name = "Первый"))

        // Повторный picker того же файла, у которого probe не удался.
        MovieSelectionStore.select(first, null, null)

        assertEquals("Неудачный probe не должен затирать известное имя", "Первый", MovieSelectionStore.name.value)
        assertNotNull("Неудачный probe не должен затирать известные параметры", MovieSelectionStore.info.value)
    }

    @Test
    fun updateWithNullKeepsKnownValues() {
        MovieSelectionStore.select(first, "Первый", MediaInfo(name = "Первый"))

        MovieSelectionStore.update(name = null, info = null)

        assertEquals("null в update — это «нет ответа», а не «значения нет»", "Первый", MovieSelectionStore.name.value)
        assertNotNull(MovieSelectionStore.info.value)
    }

    @Test
    fun anotherUriClearsPreviousName() {
        MovieSelectionStore.select(first, "Первый")

        MovieSelectionStore.select(second, null)

        assertNull("Имя прежнего фильма не должно показываться у нового", MovieSelectionStore.name.value)
        assertNull("Параметры прежнего фильма не должны достаться новому", MovieSelectionStore.info.value)
    }

    @Test
    fun setInfoWithNullKeepsKnownValues() {
        MovieSelectionStore.select(first, "Первый", MediaInfo(name = "Первый", sizeBytes = 42L))

        // Так делает selectPickedMovie, когда повторный probe того же файла
        // не дал метаданных: параметры уже известного фильма должны выжить.
        MovieSelectionStore.setInfo(null)

        assertNotNull("setInfo(null) — «ответа нет», а не сброс параметров", MovieSelectionStore.info.value)
        assertEquals(42L, MovieSelectionStore.info.value?.sizeBytes)
    }
}
