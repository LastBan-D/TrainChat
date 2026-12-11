package dev.trainchat.media

import android.net.Uri
import dev.trainchat.proto.MediaInfo

/**
 * Двухфазный резолв выбранного фильма: сначала дешёвые метаданные (имя,
 * размер, длительность), затем SHA-256.
 *
 * Имя и запись в библиотеку публикуются сразу после метаданных, поэтому
 * большой или облачный файл не держит заглушку «Фильм» и не висит в
 * библиотеке до конца хеширования. Хеш догоняет отдельным чтением.
 */
class MovieSelectionResolver(
    private val probeMetadata: suspend (Uri, String?) -> MediaInfo?,
    private val probeSha256: suspend (Uri) -> String?,
) {

    /**
     * @param onMetadata вызывается после метаданных; `false` — выбор уже
     *   неактуален, SHA-256 не считаем.
     * @return итоговый `MediaInfo` с SHA-256 (или без, если хеш не удался).
     */
    suspend fun resolve(
        uri: Uri,
        name: String?,
        onMetadata: suspend (MediaInfo?) -> Boolean,
    ): MediaInfo? {
        val metadata = probeMetadata(uri, name)
        if (!onMetadata(metadata)) return metadata
        val sha = probeSha256(uri) ?: return metadata
        return (metadata ?: MediaInfo()).copy(sha256 = sha)
    }
}
