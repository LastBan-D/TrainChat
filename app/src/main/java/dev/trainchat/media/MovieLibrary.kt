package dev.trainchat.media

import android.net.Uri
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Выбранный фильм: URI, отображаемое имя и параметры для сверки с собеседником. */
object MovieSelectionStore {

    private val _uri = MutableStateFlow<Uri?>(null)
    val uri: StateFlow<Uri?> = _uri.asStateFlow()

    private val _name = MutableStateFlow<String?>(null)
    val name: StateFlow<String?> = _name.asStateFlow()

    private val _info = MutableStateFlow<MediaInfo?>(null)
    val info: StateFlow<MediaInfo?> = _info.asStateFlow()

    private val _contentRevision = MutableStateFlow<String?>(null)
    val contentRevision: StateFlow<String?> = _contentRevision.asStateFlow()

    private val _accessLost = MutableStateFlow(false)
    val accessLost: StateFlow<Boolean> = _accessLost.asStateFlow()

    fun setAccessLost() {
        _accessLost.value = true
    }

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

    /**
     * Monotonic generation of verified content (URI plus revision/hash/size/duration),
     * independent from metadata-only changes such as a display-name update.
     */
    private val _contentGeneration = MutableStateFlow(0L)
    val contentGeneration: StateFlow<Long> = _contentGeneration.asStateFlow()

    private data class ContentKey(
        val uri: Uri?,
        val revision: String?,
        val sha256: String?,
        val sizeBytes: Long?,
        val durationMs: Long?,
    )

    private var lastContentKey: ContentKey? = null

    private fun refreshContentGeneration() {
        val uri = _uri.value
        if (uri == null) {
            lastContentKey = null
            return
        }
        val info = _info.value
        val sha = info?.sha256?.trim()?.lowercase()
        val next = ContentKey(uri, _contentRevision.value, sha, info?.sizeBytes, info?.durationMs)
        val previous = lastContentKey
        val changed = when {
            previous == null -> true
            previous.uri != uri -> true
            sha != null && previous.sha256 != null ->
                sha != previous.sha256 || !sameMetadata(previous, next)
            else -> !sameMetadata(previous, next)
        }
        if (changed) _contentGeneration.value += 1
        val keptSha = sha ?: previous?.takeIf { it.uri == uri }?.sha256
        lastContentKey = ContentKey(
            uri = uri,
            revision = next.revision,
            sha256 = keptSha,
            sizeBytes = next.sizeBytes ?: previous?.takeIf { it.uri == uri }?.sizeBytes,
            durationMs = next.durationMs ?: previous?.takeIf { it.uri == uri }?.durationMs,
        )
    }

    private fun sameMetadata(a: ContentKey, b: ContentKey): Boolean {
        val revisionConflict = a.revision != null && b.revision != null && a.revision != b.revision
        val sizeConflict = a.sizeBytes != null && b.sizeBytes != null && a.sizeBytes != b.sizeBytes
        val durationConflict = a.durationMs != null && b.durationMs != null && a.durationMs != b.durationMs
        return !revisionConflict && !sizeConflict && !durationConflict
    }

    fun setProbing(value: Boolean) {
        _probing.value = value
    }

    fun select(uri: Uri, name: String?, info: MediaInfo? = null, contentRevision: String? = null) {
        _accessLost.value = false
        // Повторный выбор того же URI (например, тап по только что
        // добавленному фильму, пока ещё считается SHA) не начинает новый
        // выбор и не должен отменять идущий хеш.
        val sameUri = _uri.value == uri
        if (!sameUri) _generation.value += 1
        _uri.value = uri
        // Неудачный probe того же файла (name/info = null) не должен
        // затирать уже известные значения: прежний файл — да, они чистятся.
        _name.value = if (sameUri) name ?: _name.value else name
        _info.value = if (sameUri) info ?: _info.value else info
        _contentRevision.value = if (sameUri && contentRevision == null) {
            _contentRevision.value
        } else {
            contentRevision
        }
        // Новый выбор снимает индикатор прошлой пробы, иначе он может
        // висеть на уже неактуальном фильме.
        _probing.value = false
        refreshContentGeneration()
    }

    fun setContentRevision(revision: String?) {
        _contentRevision.value = revision
        refreshContentGeneration()
    }

    fun setInfo(info: MediaInfo?) {
        // null — «ответа нет», а не «значений больше нет»: неудачный probe
        // не должен стирать уже известные параметры. Сброс — только clear().
        _info.value = info ?: _info.value
        refreshContentGeneration()
    }

    /** Обновить имя/параметры уже выбранного фильма, не меняя выбор и generation. */
    fun update(name: String?, info: MediaInfo?, contentRevision: String? = null) {
        // null означает «probe не дал ответа», а не «значения больше нет»:
        // известное имя/параметры переживают неудачный повторный probe.
        _name.value = name ?: _name.value
        _info.value = info ?: _info.value
        if (contentRevision != null) _contentRevision.value = contentRevision
        refreshContentGeneration()
    }

    /** Сбросить текущий выбор фильма. */
    fun clear() {
        _accessLost.value = false
        _generation.value += 1
        // Clear the selected URI before bumping the content generation so a
        // synchronous collector never sees a transient "same URI, new content"
        // state and mistakes a deselect for a file replacement.
        _uri.value = null
        _name.value = null
        _info.value = null
        _contentRevision.value = null
        _probing.value = false
        lastContentKey = null
        _contentGeneration.value += 1
    }
}

/** Compatibility facade for older internal tests; state remains owned by MovieSelectionStore. */
@Deprecated("Use MovieSelectionStore")
object MovieLibrary {
    val uri get() = MovieSelectionStore.uri
    val name get() = MovieSelectionStore.name
    val info get() = MovieSelectionStore.info
    val accessLost get() = MovieSelectionStore.accessLost
    val probing get() = MovieSelectionStore.probing
    val generation get() = MovieSelectionStore.generation

    fun setAccessLost() = MovieSelectionStore.setAccessLost()
    fun setProbing(value: Boolean) = MovieSelectionStore.setProbing(value)
    fun select(uri: Uri, name: String?, info: MediaInfo? = null) = MovieSelectionStore.select(uri, name, info)
    fun setInfo(info: MediaInfo?) = MovieSelectionStore.setInfo(info)
    fun update(name: String?, info: MediaInfo?) = MovieSelectionStore.update(name, info)
    fun clear() = MovieSelectionStore.clear()
}
