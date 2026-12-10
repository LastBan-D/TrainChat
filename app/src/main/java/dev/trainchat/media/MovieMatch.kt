package dev.trainchat.media

import dev.trainchat.proto.MediaInfo

/**
 * Локальный фильм, соответствующий фильму собеседника: сначала по SHA-256,
 * затем по размеру и длительности.
 *
 * Возвращает null, когда подбирать нечего или у пользователя уже есть
 * собственный выбор. Второе важно: автоподбор не должен перебивать фильм,
 * который пользователь только что открыл (иначе вместо нового открывается
 * старый — список библиотеки пересортировывается и эффект запускается снова).
 */
fun autoMatchMovie(
    movies: List<LibraryMovie>,
    remote: MediaInfo?,
    localSelection: String?,
): LibraryMovie? {
    if (remote == null) return null
    if (localSelection != null) return null
    return movies.firstOrNull { movie ->
        remote.sha256 != null && movie.sha256 == remote.sha256
    } ?: movies.firstOrNull { movie ->
        remote.sizeBytes != null &&
            remote.durationMs != null &&
            movie.sizeBytes == remote.sizeBytes &&
            movie.durationMs == remote.durationMs
    }
}
