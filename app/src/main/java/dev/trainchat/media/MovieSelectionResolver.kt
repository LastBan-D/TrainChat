package dev.trainchat.media

import android.net.Uri
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.CancellationException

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
        val metadata = safely { probeMetadata(uri, name) }
        if (!onMetadata(metadata) || metadata?.sha256 != null) return metadata
        val sha = safely { probeSha256(uri) } ?: return metadata
        return (metadata ?: MediaInfo()).copy(sha256 = sha)
    }

    /** Probe не должен ронять выбор целиком; отмену пробрасываем дальше. */
    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (c: CancellationException) {
        throw c
    } catch (_: Exception) {
        null
    }
}
