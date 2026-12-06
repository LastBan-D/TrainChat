package dev.trainchat.media

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Выбранный фильм. Хранится URI из системного пикера и отображаемое имя. */
object MovieLibrary {

    private val _uri = MutableStateFlow<Uri?>(null)
    val uri: StateFlow<Uri?> = _uri.asStateFlow()

    private val _name = MutableStateFlow<String?>(null)
    val name: StateFlow<String?> = _name.asStateFlow()

    fun select(uri: Uri, name: String?) {
        _uri.value = uri
        _name.value = name
    }

    fun clear() {
        _uri.value = null
        _name.value = null
    }
}
