@file:Suppress("FunctionNaming") // Верхний регистр для composable.

package dev.trainchat.ui.player

import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import dev.trainchat.R
import dev.trainchat.media.PlaybackController
import dev.trainchat.ui.theme.PlayerControlsScrim
import dev.trainchat.ui.util.formatPosition

/**
 * Тик каждые 500 мс: те же значения и та же периодичность, что были
 * в `LaunchedEffect(player)` у корня PlayerScreen, только изолированные
 * от остального экрана. Холдер и цикл живут по ключу `player` — он не
 * меняется, пока открыт экран, поэтому поведение не отличается от
 * прежних `remember`-состояний в корне.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun VideoArea(
    player: ExoPlayer,
    playerToken: Long,
    frameGeneration: Long,
    uri: android.net.Uri?,
    mismatchLabel: String?,
    playerError: String?,
    // Holder вместо трёх значений: сама область видео не читает позицию в теле
    // композабла и не рекомпозуется каждые 500 мс вместе с тиком.
    ticker: PlaybackTicker,
    controlsVisible: Boolean,
    onTap: () -> Unit,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onOpenLibrary: () -> Unit,
    onRetryError: () -> Unit,
    landscape: Boolean,
    modifier: Modifier = Modifier,
    onScrub: () -> Unit = {},
) {
    val rendered = rememberFirstVideoFrame(player, uri, frameGeneration)
    val videoLabel = stringResource(R.string.common_video_name)
    Column(modifier = modifier.semantics { testTagsAsResourceId = true }) {
        Box(
            modifier = (
                if (landscape) {
                    Modifier.fillMaxWidth().weight(1f)
                } else {
                    Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                }
                ).videoFrameMarker(rendered && uri != null, playerToken, frameGeneration, videoLabel),
            contentAlignment = Alignment.Center,
        ) {
            if (uri == null) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.common_choose_movie), color = Color.White, style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = onOpenLibrary) { Text(stringResource(R.string.common_open_library)) }
                }
            } else {
                key(player) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                useController = false
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                            }
                        },
                        update = { view ->
                            if (view.player !== player) view.player = player
                        },
                        onRelease = { view ->
                            if (view.player === player) view.player = null
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(player) {
                            detectTapGestures(
                                onTap = { onTap() },
                                onDoubleTap = { offset ->
                                    val delta = if (offset.x > size.width / 2f) 10_000L else -10_000L
                                    // Читаем состояние прямо в обработчике жеста:
                                    // подписка на State здесь не создаётся, поэтому
                                    // двойной тап не инвалидирует видео-область, а
                                    // значения всегда свежие (без rememberUpdatedState).
                                    val position = ticker.positionMs.longValue
                                    val duration = ticker.durationMs.longValue
                                    val max = duration.takeIf { it > 0 } ?: Long.MAX_VALUE
                                    onSeek((position + delta).coerceIn(0L, max))
                                },
                            )
                        },
                )
                if (mismatchLabel != null) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Text(
                            text = mismatchLabel,
                            modifier = Modifier.padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                val isBuffering by ticker.isBuffering
                if (isBuffering && playerError == null) {
                    CircularProgressIndicator(
                        modifier = Modifier.align(Alignment.Center),
                        color = Color.White,
                    )
                }
                if (playerError != null) {
                    Card(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text(
                                text = stringResource(R.string.player_error_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = playerError,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = onRetryError) {
                                    Text(stringResource(R.string.common_retry))
                                }
                                TextButton(onClick = onOpenLibrary) {
                                    Text(stringResource(R.string.common_open_library))
                                }
                            }
                        }
                    }
                }
            }
        }
        if (controlsVisible) {
            PlayerControls(
                ticker = ticker,
                onTogglePlay = onTogglePlay,
                onSeek = onSeek,
                onScrub = onScrub,
            )
        }
    }
}

private fun Modifier.videoFrameMarker(
    rendered: Boolean,
    playerToken: Long,
    generation: Long,
    label: String,
): Modifier {
    if (!rendered) return this
    // Токен экземпляра плеера и поколение контента разделены: новый marker
    // сам по себе не доказывает замену ExoPlayer.
    return testTag("trainchat_video_frame_${playerToken}_$generation").semantics { contentDescription = label }
}

@Composable
private fun rememberFirstVideoFrame(
    player: ExoPlayer,
    uri: android.net.Uri?,
    frameGeneration: Long,
): Boolean {
    var rendered by remember(player, uri, frameGeneration) {
        mutableStateOf(
            PlaybackController.peek() === player &&
                PlaybackController.renderedFrameGeneration == frameGeneration &&
                player.currentMediaItem?.localConfiguration?.uri == uri,
        )
    }
    DisposableEffect(player, uri, frameGeneration) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                rendered = true
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    return rendered
}

@Suppress("DEPRECATION")
@Composable
private fun PlayerControls(
    ticker: PlaybackTicker,
    onTogglePlay: () -> Unit,
    onSeek: (Long) -> Unit,
    onScrub: () -> Unit,
) {
    // Единственное место, читающее тик в теле: инвалидация каждые 500 мс
    // остаётся внутри панели управления и не задевает остальной экран.
    val isPlaying by ticker.isPlaying
    val positionMs by ticker.positionMs
    val durationMs by ticker.durationMs
    var scrub by remember { mutableFloatStateOf(-1f) }
    val sliderValue = if (scrub >= 0f) scrub else positionMs.toFloat()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(PlayerControlsScrim)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        val locale = LocalResources.current.configuration.locales[0]
        val positionLabel = stringResource(R.string.player_position_label, formatPosition(sliderValue.toLong(), locale))
        Slider(
            modifier = Modifier.semantics { contentDescription = positionLabel },
            value = sliderValue.coerceIn(0f, durationMs.toFloat().coerceAtLeast(1f)),
            onValueChange = {
                scrub = it
                onScrub()
            },
            onValueChangeFinished = {
                if (scrub >= 0f) onSeek(scrub.toLong())
                scrub = -1f
            },
            valueRange = 0f..durationMs.toFloat().coerceAtLeast(1f),
            enabled = durationMs > 0,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatPosition(positionMs, locale),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
            )
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { onSeek((positionMs - 10_000).coerceAtLeast(0)) }) {
                Text(stringResource(R.string.player_seek_back), color = Color.White)
            }
            IconButton(onClick = onTogglePlay) {
                if (isPlaying) {
                    Icon(
                        painter = painterResource(R.drawable.ic_pause),
                        contentDescription = stringResource(R.string.player_cd_pause),
                        tint = Color.White,
                        modifier = Modifier.size(32.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = stringResource(R.string.player_cd_play),
                        tint = Color.White,
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
            TextButton(onClick = { onSeek(positionMs + 10_000) }) {
                Text(stringResource(R.string.player_seek_forward), color = Color.White)
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = formatPosition(durationMs, locale),
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}
