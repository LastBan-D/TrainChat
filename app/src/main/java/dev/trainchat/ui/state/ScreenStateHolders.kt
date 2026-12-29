package dev.trainchat.ui.state

import android.content.Context
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionStateView
import dev.trainchat.di.UiLastSession
import dev.trainchat.di.UiRoomHistoryEntry
import dev.trainchat.di.uiAudioOffsetMs
import dev.trainchat.di.uiClearRoomHistory
import dev.trainchat.di.uiKeepScreenOnInPlayer
import dev.trainchat.di.uiPauseInBackground
import dev.trainchat.di.uiPowerSaving
import dev.trainchat.di.uiResumePosition
import dev.trainchat.di.uiSaveResumePosition
import dev.trainchat.di.uiSetAudioOffsetMs
import dev.trainchat.di.uiSetKeepScreenOnInPlayer
import dev.trainchat.di.uiSetPauseInBackground
import dev.trainchat.di.uiSetPowerSaving
import dev.trainchat.di.uiSetShowTextInNotifications
import dev.trainchat.di.uiShowTextInNotifications
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.sync.SyncEngine
import kotlinx.coroutines.flow.StateFlow

class HomeStateHolder(
    val connection: ConnectionStateView,
    val chat: ChatRepository,
    val lastSession: StateFlow<UiLastSession?>,
    private val savedSessionUsable: () -> Boolean,
) {
    fun hasSavedSession(): Boolean = savedSessionUsable()
}

class RoomsStateHolder(
    val connection: ConnectionStateView,
    val history: StateFlow<List<UiRoomHistoryEntry>>,
    private val onClearHistory: () -> Unit,
) {
    fun clearHistory() = onClearHistory()
}

class LibraryStateHolder(
    val connection: ConnectionStateView,
    private val releaseMovieGrant: (String) -> Unit,
    private val onEnsureMovieSha: (Uri) -> Unit,
    private val onSelectPickedMovie: (Uri, () -> Unit) -> Unit,
    private val onSelectLibraryMovie: (Uri, String?, dev.trainchat.proto.MediaInfo?, String?) -> Unit = { _, _, _, _ -> },
    private val onSyncSelectedMovie: (Uri, String?, dev.trainchat.proto.MediaInfo?, String?) -> Unit = { _, _, _, _ -> },
) {
    fun releaseMovieGrantUnlessSelected(uri: String) = releaseMovieGrant(uri)
    fun ensureMovieSha(uri: Uri) = onEnsureMovieSha(uri)
    fun selectPickedMovie(uri: Uri, onSelected: () -> Unit = {}) = onSelectPickedMovie(uri, onSelected)
    fun selectLibraryMovie(
        uri: Uri,
        name: String?,
        info: dev.trainchat.proto.MediaInfo?,
        contentRevision: String?,
    ) = onSelectLibraryMovie(uri, name, info, contentRevision)

    fun syncSelectedMovie(
        uri: Uri,
        name: String?,
        info: dev.trainchat.proto.MediaInfo?,
        contentRevision: String?,
    ) = onSyncSelectedMovie(uri, name, info, contentRevision)
}

/** Узкий UI-адаптер: все данные чата и соединения приходят из composition root. */
class ChatStateStore(
    val repository: ChatRepository,
    private val connection: ConnectionStateView,
    val transport: SwitchableTransport,
) {
    val messages get() = repository.messages
    val unread get() = repository.unread
    val peerTyping get() = repository.peerTyping
    val historyIssue get() = repository.historyIssue
    val historyRoom get() = repository.historyRoom
    val lastPayload get() = connection.lastPayload
    val hasOlder get() = repository.hasOlder
    val loadingOlder get() = repository.loadingOlder
    val peer get() = connection.peer
    val participants get() = connection.participants
    val connectionStatus get() = connection.status
    val deliveryIssue get() = transport.deliveryIssue
    val deliveryResult get() = transport.deliveryResult

    fun isReady(): Boolean = historyRoom.value != null && repository.isChatReady()
    suspend fun loadOlder(): Boolean = repository.loadOlder()
    fun closeRoom() = connection.closeRoom()
}

/** Связанные с плеером зависимости экрана; транспорт и граф не читаются из UI. */
class PlayerStateHolder(
    val chat: ChatStateStore,
    val connection: ConnectionStateView,
    val sync: SyncEngine,
    private val applyRemote: suspend (ExoPlayer) -> Unit,
) {
    val selectedUri get() = MovieSelectionStore.uri
    val selectedName get() = MovieSelectionStore.name
    val selectedMedia get() = MovieSelectionStore.info
    val contentGeneration get() = MovieSelectionStore.contentGeneration
    val contentRevision get() = MovieSelectionStore.contentRevision
    val playerGeneration get() = PlaybackController.generation
    val keepScreenOn get() = uiKeepScreenOnInPlayer

    fun player(context: Context): ExoPlayer = PlaybackController.get(context)
    fun markPlayed(uri: Uri) = mediaLibraryStore.markPlayed(uri)
    fun resumePosition(
        uri: String,
        revision: String? = contentRevision.value,
        sha256: String? = selectedMedia.value?.sha256,
    ): Long = uiResumePosition(uri, revision, sha256)

    fun saveResumePosition(
        uri: String,
        ms: Long,
        rev: String? = contentRevision.value,
        sha256: String? = selectedMedia.value?.sha256,
    ) {
        uiSaveResumePosition(uri, ms, rev, sha256)
    }
    suspend fun applyRemoteState(player: ExoPlayer) = applyRemote(player)
}

/** Состояние и действия Join-экрана, собранные в месте создания маршрута. */
data class JoinStateHolder(val connection: ConnectionStateView)

/** Настройки экрана получают действия через holder, а не через appGraph. */
class SettingsStateHolder(
    private val connection: ConnectionStateView,
    private val chat: ChatRepository,
) {
    val connectionStatus get() = connection.status
    val audioOffsetMs get() = uiAudioOffsetMs
    val showTextInNotifications get() = uiShowTextInNotifications
    val keepScreenOnInPlayer get() = uiKeepScreenOnInPlayer
    val powerSaving get() = uiPowerSaving
    val pauseInBackground get() = uiPauseInBackground

    fun setAudioOffset(value: Long) = uiSetAudioOffsetMs(value)
    fun setShowTextInNotifications(value: Boolean) = uiSetShowTextInNotifications(value)
    fun setKeepScreenOnInPlayer(value: Boolean) = uiSetKeepScreenOnInPlayer(value)
    fun setPowerSaving(value: Boolean) = uiSetPowerSaving(value)
    fun setPauseInBackground(value: Boolean) = uiSetPauseInBackground(value)
    fun clearMessages() = chat.clear()
    fun clearRooms() = uiClearRoomHistory()
    fun disconnect() = connection.closeRoom()
}
