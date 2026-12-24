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
    // A retained entry without a live grant cannot be prepared automatically;
    // selecting it would open the system picker on entering the Library.
    val candidates = movies.filterNot { it.accessLost }
    val remoteSha = remote.sha256?.takeIf { it.isNotBlank() }
    if (remoteSha != null) {
        candidates.firstOrNull { it.sha256 == remoteSha }?.let { return it }
    }
    return candidates.firstOrNull { movie ->
        val localSha = movie.sha256?.takeIf { it.isNotBlank() }
        // Two known but different SHA-256 hashes identify different files even
        // when size/duration collide: never fall back to metadata in that case.
        val hashCompatible = remoteSha == null || localSha == null
        hashCompatible &&
            remote.sizeBytes != null &&
            remote.durationMs != null &&
            movie.sizeBytes == remote.sizeBytes &&
            movie.durationMs == remote.durationMs
    }
}
