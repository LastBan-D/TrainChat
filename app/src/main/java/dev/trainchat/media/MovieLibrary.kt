package dev.trainchat.media

import android.net.Uri
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Выбранный фильм: URI, отображаемое имя и параметры для сверки с собеседником. */
object MovieLibrary {

    private val _uri = MutableStateFlow<Uri?>(null)
    val uri: StateFlow<Uri?> = _uri.asStateFlow()

    private val _name = MutableStateFlow<String?>(null)
    val name: StateFlow<String?> = _name.asStateFlow()

    private val _info = MutableStateFlow<MediaInfo?>(null)
    val info: StateFlow<MediaInfo?> = _info.asStateFlow()

    /** Идёт чтение имени/параметров выбранного файла (индикатор в библиотеке). */
    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing.asStateFlow()

    /**
     * Номер выбора: растёт при смене URI и очистке. Долгий probe сверяет его,
     * чтобы устаревший выбор не перетёр более новый. Повторный выбор того же
     * URI (тап по фильму в библиотеке) поколение не меняет — идущий SHA
     * остаётся актуальным.
     */
    private val _generation = MutableStateFlow(0L)
    val generation: StateFlow<Long> = _generation.asStateFlow()

    fun setProbing(value: Boolean) {
        _probing.value = value
    }

    fun select(uri: Uri, name: String?, info: MediaInfo? = null) {
        // Повторный выбор того же URI (например, тап по только что
        // добавленному фильму, пока ещё считается SHA) не начинает новый
        // выбор и не должен отменять идущий хеш.
        if (_uri.value != uri) _generation.value += 1
        _uri.value = uri
        _name.value = name
        _info.value = info
        // Новый выбор снимает индикатор прошлой пробы, иначе он может
        // висеть на уже неактуальном фильме.
        _probing.value = false
    }

    fun setInfo(info: MediaInfo?) {
        _info.value = info
    }

    /** Обновить имя/параметры уже выбранного фильма, не меняя выбор и generation. */
    fun update(name: String?, info: MediaInfo?) {
        _name.value = name
        _info.value = info
    }

    /** Сбросить выбор фильма (только для тестов). */
    fun clear() {
        _generation.value += 1
        _uri.value = null
        _name.value = null
        _info.value = null
        _probing.value = false
    }
}
