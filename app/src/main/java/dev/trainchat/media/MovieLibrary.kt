package dev.trainchat.media

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Выбранный фильм: URI, имя и SHA-256 для сверки с собеседником. */
object MovieLibrary {

    private val _uri = MutableStateFlow<Uri?>(null)
    val uri: StateFlow<Uri?> = _uri.asStateFlow()

    private val _name = MutableStateFlow<String?>(null)
    val name: StateFlow<String?> = _name.asStateFlow()

    private val _hash = MutableStateFlow<String?>(null)
    val hash: StateFlow<String?> = _hash.asStateFlow()

    private val _hashing = MutableStateFlow(false)
    val hashing: StateFlow<Boolean> = _hashing.asStateFlow()

    fun select(uri: Uri, name: String?, hash: String? = null) {
        _uri.value = uri
        _name.value = name
        _hash.value = hash
    }

    fun setHash(hash: String?) {
        _hash.value = hash
    }

    fun setHashing(value: Boolean) {
        _hashing.value = value
    }

    fun clear() {
        _uri.value = null
        _name.value = null
        _hash.value = null
        _hashing.value = false
    }
}
