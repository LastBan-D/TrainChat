package dev.trainchat.di

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.trainchat.data.SettingsStore
import dev.trainchat.data.shouldClearMovieName
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.MovieProbeTokens
import dev.trainchat.media.MovieSelectionResolver
import dev.trainchat.media.ShaProbeGuard
import dev.trainchat.proto.MediaInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Выбор фильма и досчёт SHA-256 — вынесено из [AppGraph], чтобы граф
 * зависимостей не разрастался логикой медиатеки.
 *
 * Живёт в app-scope: уход с экрана не отменяет вычисление имени/хеша.
 */
internal class MovieSelectionCoordinator(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val pickerProbeTokens: MovieProbeTokens,
    private val shaProbes: ShaProbeGuard,
) {

    /**
     * Досчитать SHA-256 для фильма, выбранного из библиотеки, если хеша нет
     * (старая запись, прерванный probe, сбой чтения в прошлой сессии).
     * Имя и метаданные не трогаем — только хеш.
     */
    fun ensureMovieSha(uri: Uri) {
        val key = uri.toString()
        // Только для записей библиотеки: SHA без имени создал бы в библиотеке
        // безымянную запись.
        if (MediaLibraryStore.movies.value.none { it.uri == key }) return
        // Picker-probe того же файла уже считает SHA, да и повторный тап по
        // записи не должен запускать второй полный расчёт.
        if (pickerProbeTokens.isActive(key)) return
        scope.launch {
            // tryStart внутри корутины: отменённый scope не оставит URI
            // навсегда в guard.
            if (!shaProbes.tryStart(key)) return@launch
            try {
                val sha = withContext(Dispatchers.IO) {
                    runCatching { MediaProbe.sha256(appContext, uri) }.getOrNull()
                } ?: return@launch
                MediaLibraryStore.upsertInfo(uri, null, MediaInfo(sha256 = sha))
                if (MovieLibrary.uri.value == uri) {
                    val current = MovieLibrary.info.value ?: MediaInfo()
                    MovieLibrary.setInfo(current.copy(sha256 = sha))
                }
            } finally {
                shaProbes.finish(key)
            }
        }
    }

    /**
     * Выбор фильма через системный picker.
     *
     * Две фазы: сначала быстрые метаданные — имя сразу уходит в UI, настройки
     * и библиотеку; затем отдельно SHA-256. Так большой/облачный файл не
     * держит заглушку до конца хеширования, но хеш всё равно считается
     * (от него зависят выбор фильма по хешу и проверка расхождения файлов).
     */
    fun selectPickedMovie(uri: Uri) {
        val key = uri.toString()
        val token = pickerProbeTokens.next(key)
        // Выбор фиксируем сразу: пользователь мог закрыть экран.
        MovieLibrary.select(uri = uri, name = null, info = null)
        // Имя прежнего файла не гасим, пока выбор не сменился: повторный
        // picker того же URI с неудачным probe не должен показывать заглушку
        // вместо уже известного имени.
        if (shouldClearMovieName(SettingsStore.movieUri, key)) {
            SettingsStore.movieName = null
        }
        SettingsStore.movieUri = key
        MovieLibrary.setProbing(true)

        // scope — Main.immediate: публикация и записи в store идут на Main,
        // поэтому не гоняются с другими выборами и сканированием библиотеки.
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    runCatching {
                        appContext.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                }

                val resolver = MovieSelectionResolver(
                    probeMetadata = { u, n -> MediaProbe.probe(appContext, u, n) },
                    probeSha256 = { u ->
                        // ensureMovieSha/restore уже считает SHA этого файла —
                        // второй полный проход по большому/облачному файлу не нужен.
                        if (shaProbes.isActive(u.toString())) {
                            null
                        } else {
                            MediaProbe.sha256(appContext, u)
                        }
                    },
                )
                val info = try {
                    resolver.resolve(uri, null) { metadata ->
                        if (!pickerProbeTokens.isCurrent(key, token)) return@resolve false
                        if (MovieLibrary.uri.value != uri || SettingsStore.movieUri != uri.toString()) {
                            return@resolve false
                        }
                        // Имя не подставляем заглушкой: при неудачном probe пусть
                        // восстановление при следующем старте перезапросит его.
                        val name = metadata?.name
                        if (name != null) SettingsStore.movieName = name
                        // update, а не select: выбор уже зафиксирован в начале.
                        MovieLibrary.update(name = name, info = metadata)
                        MediaLibraryStore.upsertInfo(uri, name, metadata)
                        true
                    }
                } finally {
                    // Индикатор гасим только у актуального picker-probe: старая
                    // корутина не должна скрыть «Проверяем файл…» у нового выбора.
                    if (pickerProbeTokens.isCurrent(key, token) && MovieLibrary.uri.value == uri) {
                        MovieLibrary.setProbing(false)
                    }
                }

                // Повторный picker того же URI делает этот результат устаревшим.
                if (!pickerProbeTokens.isCurrent(key, token)) return@launch
                // Хеш сохраняем в библиотеку для этого URI, даже если сейчас
                // выбран другой фильм: вернувшись к A позже, пользователь
                // получит готовый SHA, а не запись без хеша. Метаданные без
                // хеша для невыбранного URI не добавляем — иначе фильм попадёт
                // в библиотеку без SHA и без запущенного probe.
                if (info?.sha256 != null) MediaLibraryStore.upsertInfo(uri, info.name, info)
                if (MovieLibrary.uri.value != uri || SettingsStore.movieUri != uri.toString()) {
                    return@launch
                }
                // SHA мог успеть досчитать ensureMovieSha/restore, пока шёл
                // metadata-probe: не затираем его null-хешем.
                val storedSha = MediaLibraryStore.movies.value
                    .firstOrNull { it.uri == key }?.sha256
                MovieLibrary.setInfo(
                    if (info?.sha256 == null && storedSha != null) {
                        info?.copy(sha256 = storedSha)
                    } else {
                        info
                    },
                )
                // null-имя не затирает уже известное имя записи в библиотеке.
                MediaLibraryStore.upsertInfo(uri, MovieLibrary.name.value, info)
            } finally {
                pickerProbeTokens.finish(key, token)
                // SHA picker не получился (или был пропущен из-за guard), но
                // файл уже в библиотеке: досчитываем, чтобы выбор из библиотеки
                // не остался без хеша. ensureMovieSha сам проверит запись.
                if (MovieLibrary.uri.value == uri &&
                    SettingsStore.movieUri == key &&
                    MovieLibrary.info.value?.sha256 == null
                ) {
                    ensureMovieSha(uri)
                }
            }
        }
    }
}
