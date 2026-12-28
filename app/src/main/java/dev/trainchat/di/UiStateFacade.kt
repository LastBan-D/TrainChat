package dev.trainchat.di

import dev.trainchat.data.LastSession
import dev.trainchat.data.RoomHistoryEntry
import dev.trainchat.data.RoomHistoryIssue
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.net.LocalAddresses
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** UI-facing aliases keep screen types decoupled from the persistence layer. */
typealias UiLastSession = LastSession
typealias UiRoomHistoryEntry = RoomHistoryEntry
typealias UiRoomHistoryIssue = RoomHistoryIssue

val uiLastSession: StateFlow<UiLastSession?> get() = RoomHistoryRepository.lastSession
val uiRoomHistoryEntries: StateFlow<List<UiRoomHistoryEntry>> get() = RoomHistoryRepository.entries
val uiRoomHistoryIssue: StateFlow<UiRoomHistoryIssue?> get() = RoomHistoryRepository.issue
val uiRoomHistoryLoaded: StateFlow<Boolean> get() = RoomHistoryRepository.loaded

fun uiClearRoomHistory() = RoomHistoryRepository.clearAsync()
fun uiRetryRoomHistoryAsync() = RoomHistoryRepository.retryAsync()

val uiNotificationPermissionAsked: Boolean get() = SettingsStore.notificationPermissionAsked
fun uiMarkNotificationPermissionAsked() {
    SettingsStore.notificationPermissionAsked = true
}

val uiKeepScreenOnInPlayer: Boolean get() = SettingsStore.keepScreenOnInPlayer
fun uiSetKeepScreenOnInPlayer(value: Boolean) {
    SettingsStore.keepScreenOnInPlayer = value
}

val uiAudioOffsetMs: Long get() = SettingsStore.audioOffsetMs
fun uiSetAudioOffsetMs(value: Long) {
    SettingsStore.audioOffsetMs = value
}

val uiShowTextInNotifications: Boolean get() = SettingsStore.showTextInNotifications
fun uiSetShowTextInNotifications(value: Boolean) {
    SettingsStore.showTextInNotifications = value
}

val uiPowerSaving: Boolean get() = SettingsStore.powerSaving
fun uiSetPowerSaving(value: Boolean) {
    SettingsStore.powerSaving = value
}

val uiPauseInBackground: Boolean get() = SettingsStore.pauseInBackground
fun uiSetPauseInBackground(value: Boolean) {
    SettingsStore.pauseInBackground = value
}

fun uiResumePosition(
    uri: String,
    revision: String? = null,
    sha256: String? = null,
): Long = SettingsStore.resumePosition(uri, revision, sha256)

fun uiSaveResumePosition(
    uri: String,
    ms: Long,
    rev: String? = null,
    sha256: String? = null,
) = SettingsStore.setResumePosition(uri, ms, rev, sha256)

/** Diagnostics reads for UI screens, keeping settings and address enumeration behind di. */
suspend fun localInterfaceCount(): Int = withContext(Dispatchers.IO) {
    LocalAddresses.entries().size
}
