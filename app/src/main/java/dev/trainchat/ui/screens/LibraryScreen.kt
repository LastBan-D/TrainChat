package dev.trainchat.ui.screens

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.trainchat.R
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaPermissions
import dev.trainchat.media.MediaStoreScanner
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.asUri
import dev.trainchat.media.autoMatchMovie
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.proto.MediaInfo
import dev.trainchat.ui.components.MovieThumbnail
import dev.trainchat.ui.components.TcEmptyState
import dev.trainchat.ui.components.TcLoadingState
import dev.trainchat.ui.components.TcScreenTopBar
import dev.trainchat.ui.state.LibraryStateHolder
import dev.trainchat.ui.util.formatDuration
import dev.trainchat.ui.util.formatFileSize
import kotlinx.coroutines.launch

private enum class LibraryView { Grid, List }

@Composable
@Suppress("CyclomaticComplexMethod")
fun LibraryScreen(
    onOpenPlayer: () -> Unit,
    state: LibraryStateHolder,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val movies by mediaLibraryStore.movies.collectAsState()
    val selectedUri by MovieSelectionStore.uri.collectAsState()

    var query by rememberSaveable { mutableStateOf("") }
    var view by rememberSaveable { mutableStateOf(LibraryView.List) }
    var openPlayerAfterPicking by rememberSaveable { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showMediaSettings by remember { mutableStateOf(false) }
    // Строки ошибок для корутин и permission-колбэков: внутри них
    // `context.getString` не учитывает смену конфигурации
    // (LocalContextGetResourceValueCall).
    val notFoundText = stringResource(R.string.lib_error_not_found)
    val noMediaPermissionText = stringResource(R.string.lib_error_no_permission)
    val scanFailedText = stringResource(R.string.library_scan_failed)

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val openPlayer = openPlayerAfterPicking
        openPlayerAfterPicking = false
        if (uri != null) {
            // Всё разрешение имени/параметров — в app-scope (A6b): закрытие
            // экрана больше не оставляет «Фильм» в настройках, а заглушка в
            // MovieSelectionStore.info не уходит собеседнику.
            state.selectPickedMovie(uri) {
                if (openPlayer) scope.launch { onOpenPlayer() }
            }
        }
    }
    fun pickMovie(openPlayer: Boolean = false) {
        openPlayerAfterPicking = openPlayer
        picker.launch(arrayOf("video/*"))
    }

    fun select(movie: LibraryMovie) {
        if (movie.accessLost) {
            // A retained SAF entry without a persisted grant needs a fresh picker grant.
            pickMovie(openPlayer = true)
            return
        }
        val info = MediaInfo(
            name = movie.name,
            sizeBytes = movie.sizeBytes,
            durationMs = movie.durationMs,
            sha256 = movie.sha256,
        )
        state.selectLibraryMovie(movie.asUri(), movie.name, info, movie.contentRevision)
        onOpenPlayer()
    }

    fun startScan(silent: Boolean = false) {
        if (scanning) return
        scanning = true
        scope.launch {
            error = null
            try {
                val result = MediaStoreScanner.refreshLibrary(context) { fullMediaAccess(context) }
                if (!silent) {
                    error = when (result) {
                        MediaStoreScanner.RefreshResult.FOUND -> null
                        MediaStoreScanner.RefreshResult.EMPTY -> notFoundText
                        MediaStoreScanner.RefreshResult.FAILED -> scanFailedText
                    }
                }
            } finally {
                scanning = false
            }
        }
    }

    val scanPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        if (hasMediaAccess(context, grants)) {
            showMediaSettings = false
            startScan()
        } else {
            error = noMediaPermissionText
            showMediaSettings = true
        }
    }

    fun scanWithPermission() {
        // Partial Android 14 access can hide newer files. Reopen the system
        // picker so the user can extend the selected media set.
        if (fullMediaAccess(context)) {
            startScan()
        } else {
            scanPermissionLauncher.launch(mediaPermissions())
        }
    }

    fun openMediaSettings() {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    "package:${context.packageName}".toUri(),
                ),
            )
        }
    }

    // Возврат в приложение: обновляем список из MediaStore, если доступ уже
    // выдан (в том числе частичный). Новый запрос разрешений здесь не
    // запускается — только по кнопке «Сканировать».
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { mediaLibraryStore.refreshAccessState() }
                if (hasMediaAccess(context)) {
                    showMediaSettings = false
                    startScan(silent = true)
                }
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
        // До расчёта SHA-256 различаем файлы по URI.
        .distinctBy { movie -> movie.sha256?.takeIf { it.isNotBlank() } ?: "uri:${movie.uri}" }

    ObserveMovieSelection(state, movies, selectedUri)

    Column(modifier = Modifier.fillMaxSize()) {
        TcScreenTopBar(
            title = stringResource(R.string.common_library),
            actions = {
                IconButton(onClick = { view = if (view == LibraryView.Grid) LibraryView.List else LibraryView.Grid }) {
                    Icon(
                        imageVector = if (view == LibraryView.Grid) Icons.Filled.Menu else Icons.AutoMirrored.Filled.List,
                        contentDescription = stringResource(
                            if (view == LibraryView.Grid) R.string.lib_cd_as_list else R.string.lib_cd_as_grid,
                        ),
                    )
                }
                IconButton(onClick = { pickMovie() }) {
                    Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.common_add_movie))
                }
            },
        )

        BoxWithConstraints(Modifier.weight(1f)) {
            val empty = filtered.isEmpty() && !scanning
            val shortViewport = maxHeight < 460.dp
            // Keep the field mounted across the last match. Only empty content
            // scrolls as a unit so the movie grid always has bounded height.
            val scroll = if (empty) Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp) else Modifier
            Column(Modifier.fillMaxSize().then(scroll)) {
                LibrarySearchField(query, { query = it }) { query = "" }
                LibraryStorageStatus(scanning, filtered.size, error, showMediaSettings, ::scanWithPermission, ::openMediaSettings)
                if (empty) {
                    LibraryEmptyResults(query, shortViewport, { query = "" }, ::pickMovie)
                } else {
                    Box(modifier = Modifier.weight(1f)) {
                        MovieResults(filtered, view, selectedUri, ::select)
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryEmptyResults(
    query: String,
    shortViewport: Boolean,
    onResetSearch: () -> Unit,
    onPickMovie: () -> Unit,
) {
    val hasQuery = query.isNotBlank()
    TcEmptyState(
        title = stringResource(
            if (hasQuery) R.string.common_search_no_results else R.string.lib_empty_title,
        ),
        message = stringResource(
            if (hasQuery) R.string.common_search_no_results_hint else R.string.lib_empty_message,
        ),
        modifier = Modifier.fillMaxWidth(),
        actionLabel = stringResource(
            if (hasQuery) R.string.common_search_reset else R.string.common_add_movie,
        ),
        onAction = if (hasQuery) onResetSearch else onPickMovie,
        compact = shortViewport || LocalDensity.current.fontScale >= 1.2f,
    )
}

@Composable
private fun LibrarySearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        placeholder = { Text(stringResource(R.string.lib_search_hint)) },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            {
                IconButton(onClick = onClear) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.common_search_reset),
                    )
                }
            }
        } else {
            null
        },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
    )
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
            .clickable(onClick = onClick)
            .semantics { this.selected = selected },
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
                    contentRevision = movie.contentRevision,
                )
                formatDuration(movie.durationMs, LocalResources.current.configuration.locales[0])?.let { duration ->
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
            if (movie.accessLost) {
                Text(
                    text = stringResource(R.string.lib_error_movie_access),
                    modifier = Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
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
            .clickable(onClick = onClick)
            .semantics { this.selected = selected },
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
                contentRevision = movie.contentRevision,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = movie.name,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val meta = listOfNotNull(
                    formatDuration(movie.durationMs, LocalResources.current.configuration.locales[0]),
                    formatFileSize(LocalResources.current, movie.sizeBytes),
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
                        text = stringResource(R.string.lib_recent),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                    )
                }
                if (movie.accessLost) {
                    Text(
                        text = stringResource(R.string.lib_error_movie_access),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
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

/** Android 14+ понимает частичный доступ отдельным разрешением. */
private fun mediaPermissions(): Array<String> = MediaPermissions.required()

/**
 * Полный или частичный доступ к видео. При частичном доступе на Android 14+
 * `READ_MEDIA_VIDEO` остаётся DENIED, а `READ_MEDIA_VISUAL_USER_SELECTED`
 * выдан — проверять нужно оба.
 */
private fun hasMediaAccess(
    context: Context,
    grants: Map<String, Boolean>? = null,
): Boolean = MediaPermissions.hasAccess(Build.VERSION.SDK_INT) { permission ->
    grants?.get(permission) ?: (
        ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
        )
}

/** Полный доступ (не только к выбранным файлам): только он позволяет чистить библиотеку. */
private fun fullMediaAccess(context: Context): Boolean = MediaPermissions.hasFullAccess(Build.VERSION.SDK_INT) { permission ->
    ContextCompat.checkSelfPermission(context, permission) ==
        PackageManager.PERMISSION_GRANTED
}

internal fun selectedMovieForUri(
    movies: List<LibraryMovie>,
    selectedUri: android.net.Uri?,
): LibraryMovie? = movies.firstOrNull { it.uri == selectedUri?.toString() }

@Composable
private fun ObserveMovieSelection(state: LibraryStateHolder, movies: List<LibraryMovie>, selectedUri: android.net.Uri?) {
    val selectedMovie = selectedMovieForUri(movies, selectedUri)
    LaunchedEffect(
        selectedUri,
        selectedMovie?.uri,
        selectedMovie?.contentRevision,
        selectedMovie?.sha256,
        selectedMovie?.sizeBytes,
        selectedMovie?.name,
        selectedMovie?.accessLost,
    ) {
        val movie = selectedMovie ?: return@LaunchedEffect
        if (movie.accessLost) {
            state.releaseMovieGrantUnlessSelected(movie.uri)
            return@LaunchedEffect
        }
        state.syncSelectedMovie(
            movie.asUri(),
            movie.name,
            MediaInfo(
                name = movie.name,
                sizeBytes = movie.sizeBytes,
                durationMs = movie.durationMs,
                sha256 = movie.sha256,
            ),
            movie.contentRevision,
        )
    }

    // Если в комнате уже выбран фильм, автоматически подбираем его локально:
    // сначала по SHA-256, затем по размеру и длительности.
    //
    // Только пока локально ничего не выбрано. Иначе автоподбор перебивал
    // явный выбор: при открытии плеера `movies` пересортировывается
    // (`markPlayed`), эффект перезапускается и возвращает фильм собеседника —
    // в итоге открывался старый фильм вместо выбранного нового.
    val peerInfo by state.connection.peer.collectAsState()
    val remoteMedia = peerInfo?.media
    LaunchedEffect(remoteMedia?.sha256, remoteMedia?.sizeBytes, remoteMedia?.durationMs, movies) {
        val matched = autoMatchMovie(
            movies = movies,
            remote = remoteMedia,
            localSelection = MovieSelectionStore.uri.value?.toString(),
        ) ?: return@LaunchedEffect
        // Auto-match must never launch the system picker on its own: only bind
        // a currently accessible entry directly to the selected movie.
        if (matched.accessLost) return@LaunchedEffect
        state.selectLibraryMovie(
            matched.asUri(),
            matched.name,
            MediaInfo(
                name = matched.name,
                sizeBytes = matched.sizeBytes,
                durationMs = matched.durationMs,
                sha256 = matched.sha256,
            ),
            matched.contentRevision,
        )
    }
}

@Composable
private fun MovieResults(
    filtered: List<LibraryMovie>,
    view: LibraryView,
    selectedUri: android.net.Uri?,
    select: (LibraryMovie) -> Unit,
) {
    when {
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
                    onClick = { select(movie) },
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
                    onClick = { select(movie) },
                )
            }
        }
    }
}

@Composable
private fun LibraryStorageStatus(
    scanning: Boolean,
    count: Int,
    error: String?,
    settings: Boolean,
    scan: () -> Unit,
    open: () -> Unit,
) {
    val loadState by mediaLibraryStore.loadState.collectAsState()
    val saveFailed by mediaLibraryStore.saveFailed.collectAsState()
    val failed = loadState is dev.trainchat.media.MediaLibraryLoadState.Failed || saveFailed
    LibraryScanStatus(
        scanning,
        count,
        if (failed) stringResource(R.string.lib_storage_error) else error,
        settings && !failed,
        if (failed) mediaLibraryStore::retryLoad else scan,
        open,
    )
}

@Composable
private fun LibraryScanStatus(
    scanning: Boolean,
    resultCount: Int,
    error: String?,
    showMediaSettings: Boolean,
    scanWithPermission: () -> Unit,
    openMediaSettings: () -> Unit,
) {
    val probing by MovieSelectionStore.probing.collectAsState()
    val accessLost by MovieSelectionStore.accessLost.collectAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = when {
                scanning -> stringResource(R.string.lib_scanning)
                resultCount == 0 -> stringResource(R.string.lib_no_videos)
                else -> pluralStringResource(R.plurals.lib_video_count, resultCount, resultCount)
            },
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = { scanWithPermission() }, enabled = !scanning) {
            Text(stringResource(R.string.lib_scan))
        }
    }

    (error ?: stringResource(R.string.lib_error_movie_access).takeIf { accessLost })?.let {
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            if (showMediaSettings) {
                TextButton(onClick = openMediaSettings) {
                    Text(stringResource(R.string.common_open_settings))
                }
            }
        }
    }

    if (scanning || probing) {
        TcLoadingState(
            message = stringResource(if (scanning) R.string.lib_loading_scanning else R.string.lib_loading_probe),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
