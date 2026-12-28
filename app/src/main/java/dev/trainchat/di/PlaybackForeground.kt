package dev.trainchat.di

import android.content.Context
import dev.trainchat.service.PlaybackService

/** Starts the foreground playback service without exposing the service layer to UI. */
fun startPlaybackService(context: Context) {
    PlaybackService.start(context)
}
