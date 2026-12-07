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

    fun select(uri: Uri, name: String?, info: MediaInfo? = null) {
        _uri.value = uri
        _name.value = name
        _info.value = info
    }

    fun setInfo(info: MediaInfo?) {
        _info.value = info
    }

    fun clear() {
        _uri.value = null
        _name.value = null
        _info.value = null
    }
}
