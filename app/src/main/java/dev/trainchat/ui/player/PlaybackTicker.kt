package dev.trainchat.ui.player

import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateOf

/** Частые изменения читают панели плеера, чтобы не пересобирался весь экран с чатом. */
@Stable
internal class PlaybackTicker {
    val positionMs = mutableStateOf(0L)
    val durationMs = mutableStateOf(0L)
    val isPlaying = mutableStateOf(false)
    val isBuffering = mutableStateOf(false)
    val syncErrorMs = mutableStateOf<Long?>(null)
}
