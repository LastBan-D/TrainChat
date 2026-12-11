package dev.trainchat.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MediaProbe
import dev.trainchat.media.MediaStoreScanner
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.asUri
import dev.trainchat.media.autoMatchMovie
import dev.trainchat.proto.MediaInfo
import dev.trainchat.ui.components.MovieThumbnail
import dev.trainchat.ui.components.TcEmptyState
import dev.trainchat.ui.components.TcLoadingState
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.util.formatDuration
import dev.trainchat.ui.util.formatFileSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LibraryView { Grid, List }

@Composable
fun LibraryScreen(
    onOpenPlayer: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val movies by MediaLibraryStore.movies.collectAsState()
    val selectedUri by MovieLibrary.uri.collectAsState()

    var query by remember { mutableStateOf("") }
    var view by remember { mutableStateOf(LibraryView.List) }
    var scanning by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var probeInProgress by remember { mutableStateOf(false) }

    fun select(movie: LibraryMovie) {
        val info = MediaInfo(
            name = movie.name,
            sizeBytes = movie.sizeBytes,
            durationMs = movie.durationMs,
            sha256 = movie.sha256,
        )
        MovieLibrary.select(movie.asUri(), movie.name, info)
        SettingsStore.movieUri = movie.uri
        SettingsStore.movieName = movie.name
    }

    fun probeAndStore(uri: Uri, name: String) {
        scope.launch {
            probeInProgress = true
            val info = withContext(Dispatchers.IO) {
                MediaProbe.probe(context, uri, name, computeSha256 = true)
            }
            if (MovieLibrary.uri.value == uri) {
                MovieLibrary.setInfo(info)
            }
            MediaLibraryStore.upsertInfo(uri, name, info)
            probeInProgress = false
        }
    }

    fun startScan(silent: Boolean = false) {
        scope.launch {
            scanning = true
            error = null
            val found = MediaStoreScanner.scan(context)
            MediaLibraryStore.addAll(found)
            // Убираем записи, файлы которых уже удалены с телефона.
            val stale = withContext(Dispatchers.IO) {
                MediaLibraryStore.movies.value
                    .filterNot { fileExists(context, it.uri) }
                    .map { it.uri }
            }
            stale.forEach { uri ->
                try {
                    MediaLibraryStore.remove(uri.toUri())
                } catch (_: Exception) {
                    // запись уже удалена
                }
            }
            // Повторный запрос при возврате в приложение не должен ругаться
            // «видео не найдены»: пользователь мог ещё ничего не выбрать.
            if (found.isEmpty() && !silent) {
                error = "Видео не найдены. Добавьте файл вручную."
            }
            scanning = false
        }
    }

    val scanPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (hasMediaAccess(context, grants)) {
            startScan()
        } else {
            error = "Нет доступа к видео. Разрешите чтение медиа."
        }
    }

    fun scanWithPermission() {
        if (hasMediaAccess(context)) {
            startScan()
        } else {
            scanPermissionLauncher.launch(mediaPermissions())
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            // Выбор фиксируем сразу и синхронно: если экран закроют до конца
            // запроса имени, файл всё равно останется выбранным. Имя-заглушку
            // не сохраняем в настройки: при следующем старте оно разрешится
            // заново из ContentResolver.
            MovieLibrary.select(uri, "Фильм", MediaInfo(name = "Фильм"))
            SettingsStore.movieUri = uri.toString()
            SettingsStore.movieName = null

            // Колбэк вызывается на Main: persistable-грант и ContentResolver.query
            // уводим в IO, иначе выбор облачного документа подвешивает кадр.
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.takePersistableUriPermission(
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION,
                        )
                    }
                } catch (_: SecurityException) {
                    // некоторые файловые менеджеры не дают persistable-доступ
                }
                val name = withContext(Dispatchers.IO) { displayName(context, uri) }
                if (MovieLibrary.uri.value == uri) {
                    val info = MediaInfo(name = name)
                    MovieLibrary.select(uri, name, info)
                    SettingsStore.movieName = name
                    MediaLibraryStore.upsertInfo(uri, name, info)
                    probeAndStore(uri, name)
                }
            }
        }
    }

    // Возврат в приложение: обновляем список из MediaStore, если доступ уже
    // выдан (в том числе частичный). Новый запрос разрешений здесь не
    // запускается — только по кнопке «Сканировать».
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && hasMediaAccess(context)) {
                startScan(silent = true)
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val filtered = movies
        .filter { query.isBlank() || it.name.contains(query, ignoreCase = true) }
        .sortedByDescending { it.lastPlayedAt ?: it.addedAt }
        // Один и тот же файл может лежать в нескольких папках (WhatsApp,
        // Download, Movies). Показываем его один раз — самый свежий экземпляр.
        // Пока SHA-256 не посчитан, сверяем по размеру и длительности.
        .distinctBy { movie ->
            movie.sha256 ?: if (movie.sizeBytes != null && movie.durationMs != null) {
                "s:${movie.sizeBytes}|${movie.durationMs}"
            } else {
                "n:${movie.name}"
            }
        }

    // Если в комнате уже выбран фильм, автоматически подбираем его локально:
    // сначала по SHA-256, затем по размеру и длительности.
    //
    // Только пока локально ничего не выбрано. Иначе автоподбор перебивал
    // явный выбор: при открытии плеера `movies` пересортировывается
    // (`markPlayed`), эффект перезапускается и возвращает фильм собеседника —
    // в итоге открывался старый фильм вместо выбранного нового.
    val peerInfo by AppGraph.connection.peer.collectAsState()
    val remoteMedia = peerInfo?.media
    LaunchedEffect(remoteMedia?.sha256, remoteMedia?.sizeBytes, remoteMedia?.durationMs, movies) {
        autoMatchMovie(
            movies = movies,
            remote = remoteMedia,
            localSelection = MovieLibrary.uri.value?.toString(),
        )?.let { select(it) }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(
            title = "Библиотека",
            actions = {
                IconButton(onClick = { view = if (view == LibraryView.Grid) LibraryView.List else LibraryView.Grid }) {
                    Icon(
                        imageVector = if (view == LibraryView.Grid) Icons.Filled.Menu else Icons.AutoMirrored.Filled.List,
                        contentDescription = if (view == LibraryView.Grid) "Показать списком" else "Показать сеткой",
                    )
                }
                IconButton(onClick = { picker.launch(arrayOf("video/*")) }) {
                    Icon(Icons.Filled.Add, contentDescription = "Добавить фильм")
                }
            },
        )

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            placeholder = { Text("Поиск по библиотеке") },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    scanning -> "Сканируем…"
                    filtered.isEmpty() -> "Нет видео"
                    else -> "${filtered.size} видео"
                },
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = { scanWithPermission() }, enabled = !scanning) {
                Text("Сканировать")
            }
        }

        error?.let {
            Text(
                text = it,
                modifier = Modifier.padding(horizontal = 16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        if (scanning || probeInProgress) {
            TcLoadingState(
                message = if (scanning) "Ищем видео в памяти…" else "Проверяем файл…",
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Box(modifier = Modifier.weight(1f)) {
            when {
                filtered.isEmpty() && !scanning -> TcEmptyState(
                    title = "Библиотека пуста",
                    message = "Добавьте видео вручную или найдите файлы в памяти устройства.",
                    modifier = Modifier.fillMaxSize(),
                    actionLabel = "Добавить фильм",
                    onAction = { picker.launch(arrayOf("video/*")) },
                )

                view == LibraryView.Grid -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(150.dp),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(filtered, key = { it.uri }) { movie ->
                        MovieGridCard(
                            movie = movie,
                            selected = movie.uri == selectedUri?.toString(),
                            onClick = {
                                select(movie)
                                onOpenPlayer()
                            },
                        )
                    }
                }

                else -> LazyColumn(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered, key = { it.uri }) { movie ->
                        MovieListRow(
                            movie = movie,
                            selected = movie.uri == selectedUri?.toString(),
                            onClick = {
                                select(movie)
                                onOpenPlayer()
                            },
                        )
                    }
                }
            }
        }


    }
}

@Composable
private fun MovieGridCard(
    movie: LibraryMovie,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        border = if (selected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            null
        },
    ) {
        Column {
            Box {
                MovieThumbnail(
                    uri = movie.asUri(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .aspectRatio(16f / 9f),
                    contentDescription = movie.name,
                )
                formatDuration(movie.durationMs)?.let { duration ->
                    Text(
                        text = duration,
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.65f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                    )
                }
            }
            Text(
                text = movie.name,
                modifier = Modifier.padding(10.dp),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MovieListRow(
    movie: LibraryMovie,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            MovieThumbnail(
                uri = movie.asUri(),
                modifier = Modifier
                    .width(96.dp)
                    .aspectRatio(16f / 9f)
                    .clip(RoundedCornerShape(10.dp)),
                contentDescription = movie.name,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = movie.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = listOfNotNull(
                    formatDuration(movie.durationMs),
                    formatFileSize(movie.sizeBytes),
                ).joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                movie.lastPlayedAt?.let {
                    Text(
                        text = "Недавно",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            if (selected) {
                Text(
                    text = "✓",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

private fun displayName(context: android.content.Context, uri: Uri): String {
    val cursor = context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null,
    )
    cursor?.use { if (it.moveToFirst()) return it.getString(0) }
    return uri.lastPathSegment ?: "Фильм"
}

/** Существует ли ещё файл по URI (MediaStore или SAF). */
private fun fileExists(context: Context, uri: String): Boolean = runCatching {
    context.contentResolver
        .openAssetFileDescriptor(uri.toUri(), "r")
        ?.use { true } ?: false
}.getOrDefault(false)

/** Android 14+ понимает частичный доступ отдельным разрешением. */
private fun mediaPermissions(): Array<String> = when {
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
    )
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
        Manifest.permission.READ_MEDIA_VIDEO,
    )
    else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
}

/**
 * Полный или частичный доступ к видео. При частичном доступе на Android 14+
 * `READ_MEDIA_VIDEO` остаётся DENIED, а `READ_MEDIA_VISUAL_USER_SELECTED`
 * выдан — проверять нужно оба.
 */
private fun hasMediaAccess(
    context: Context,
    grants: Map<String, Boolean>? = null,
): Boolean {
    fun granted(permission: String): Boolean =
        grants?.get(permission) ?: (
            ContextCompat.checkSelfPermission(context, permission) ==
                PackageManager.PERMISSION_GRANTED
            )

    return when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            granted(Manifest.permission.READ_MEDIA_VIDEO) ||
                granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
            granted(Manifest.permission.READ_MEDIA_VIDEO)
        else -> granted(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
}
