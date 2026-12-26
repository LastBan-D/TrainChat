package dev.trainchat.ui.state

import android.content.Context
import android.net.Uri
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.RoomHistoryCipher
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.MediaInfo
import dev.trainchat.sync.SyncEngine
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.samplePeer
import java.io.File
import java.lang.reflect.Proxy
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Delegating behavior of all UI state holders (state flows, callbacks, persistence). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ScreenStateHoldersCoverageTest {
    private lateinit var context: Context
    private lateinit var scope: CoroutineScope
    private lateinit var transport: SwitchableTransport
    private lateinit var repository: ChatRepository
    private val cipher = PassThroughCipher()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        initCoverageUiEnvironment()
        MovieSelectionStore.clear()
        cleanupHistoryFiles()
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = SwitchableTransport(scope)
        repository = ChatRepository(
            transport = transport,
            scope = scope,
            expectedRoom = { "coverage-room" },
        ).apply { start() }
    }

    @After
    fun tearDown() {
        scope.cancel()
        MovieSelectionStore.clear()
        resetCoverageUiEnvironment()
        cleanupHistoryFiles()
        RoomHistoryRepository.resetForTests(PassThroughCipher())
    }

    private fun cleanupHistoryFiles() {
        listOf("room_history.enc", "room_history.enc.bak", "room_history.enc.tmp", "room_history.enc.tmp.write")
            .forEach { File(context.filesDir, it).delete() }
    }

    private fun payload() = PairingPayload(
        port = 5555,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 5 }),
        displayName = "Зал",
        hostAddress = "192.168.1.10",
    )

    @Test
    fun `home and rooms holders delegate saved session and clear history callbacks`() {
        var savedUsable = false
        val home = HomeStateHolder(FakeConnectionStateView(), repository, MutableStateFlow(null)) { savedUsable }
        assertFalse(home.hasSavedSession())
        savedUsable = true
        assertTrue(home.hasSavedSession())

        var cleared = 0
        val rooms = RoomsStateHolder(FakeConnectionStateView(), MutableStateFlow(emptyList())) { cleared += 1 }
        rooms.clearHistory()
        assertEquals(1, cleared)
    }

    @Test
    fun `library holder forwards every movie action and defaults are harmless`() {
        val grants = mutableListOf<String>()
        val shas = mutableListOf<Uri>()
        val picked = mutableListOf<Uri>()
        val selected = mutableListOf<List<Any?>>()
        val synced = mutableListOf<List<Any?>>()
        val holder = LibraryStateHolder(
            connection = FakeConnectionStateView(),
            releaseMovieGrant = { grants += it },
            onEnsureMovieSha = { shas += it },
            onSelectPickedMovie = { uri, onSelected ->
                picked += uri
                onSelected()
            },
            onSelectLibraryMovie = { uri, name, info, revision -> selected += listOf(uri, name, info, revision) },
            onSyncSelectedMovie = { uri, name, info, revision -> synced += listOf(uri, name, info, revision) },
        )
        val uri = Uri.parse("content://movie/1")
        val info = MediaInfo(name = "Матрица", sha256 = "a".repeat(64))
        holder.releaseMovieGrantUnlessSelected("content://movie/1")
        holder.ensureMovieSha(uri)
        holder.selectPickedMovie(uri)
        holder.selectLibraryMovie(uri, "Матрица", info, "rev-1")
        holder.syncSelectedMovie(uri, "Матрица", info, "rev-1")

        assertEquals(listOf("content://movie/1"), grants)
        assertEquals(listOf(uri), shas)
        assertEquals(listOf(uri), picked)
        assertEquals(listOf(listOf<Any?>(uri, "Матрица", info, "rev-1")), selected)
        assertEquals(listOf(listOf<Any?>(uri, "Матрица", info, "rev-1")), synced)

        val defaults = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        defaults.selectLibraryMovie(uri, null, null, null)
        defaults.syncSelectedMovie(uri, null, null, null)
    }

    @Test
    fun `chat state store exposes repository connection and transport state`() = runBlocking {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Connected,
            peer = samplePeer("Аня"),
            participants = listOf(dev.trainchat.proto.Participant(id = "p", name = "Аня")),
        )
        val store = ChatStateStore(repository, connection, transport)

        // Before any room is selected historyRoom is null and the store is not ready.
        assertFalse(store.isReady())
        assertSame(repository.messages, store.messages)
        assertSame(repository.unread, store.unread)
        assertSame(repository.peerTyping, store.peerTyping)
        assertSame(repository.historyIssue, store.historyIssue)
        assertSame(repository.historyRoom, store.historyRoom)
        assertSame(repository.hasOlder, store.hasOlder)
        assertSame(repository.loadingOlder, store.loadingOlder)
        assertSame(transport.deliveryIssue, store.deliveryIssue)
        assertSame(transport.deliveryResult, store.deliveryResult)
        assertEquals(connection.peer.value, store.peer.value)
        assertEquals(connection.participants.value, store.participants.value)
        assertEquals(connection.status.value, store.connectionStatus.value)

        repository.switchRoom("coverage-room")
        assertTrue(store.isReady())
        assertFalse("repository without paged store cannot load older", store.loadOlder())
        assertEquals("Проверка", repository.send("Проверка")?.text)
        assertEquals(1, store.messages.value.size)

        store.closeRoom()
        assertEquals(1, connection.closeRoomCalls)

        val mismatchConnection = FakeConnectionStateView()
        val mismatchRepo = ChatRepository(
            transport = SwitchableTransport(scope),
            scope = scope,
            expectedRoom = { "other-room" },
        ).apply {
            start()
            switchRoom("coverage-room")
        }
        val mismatchStore = ChatStateStore(mismatchRepo, mismatchConnection, SwitchableTransport(scope))
        assertEquals("coverage-room", mismatchStore.historyRoom.value)
        assertFalse("messy expected room must make store not ready", mismatchStore.isReady())
    }

    @Test
    fun `player holder exposes selection settings resume state and delegates playback calls`() {
        val connection = FakeConnectionStateView()
        val sync = SyncEngine(transport = transport, scope = scope, isHost = { false })
        val chat = ChatStateStore(repository, connection, transport)
        var remoteApplied: ExoPlayer? = null
        val holder = PlayerStateHolder(chat, connection, sync) { remoteApplied = it }

        val uri = Uri.parse("content://movie/9")
        val info = MediaInfo(name = "Фильм", durationMs = 60_000L, sha256 = "b".repeat(64))
        MovieSelectionStore.select(uri, "Фильм", info, "rev-2")
        assertEquals(uri, holder.selectedUri.value)
        assertEquals("Фильм", holder.selectedName.value)
        assertEquals(info, holder.selectedMedia.value)
        assertEquals("rev-2", holder.contentRevision.value)
        assertEquals(MovieSelectionStore.contentGeneration.value, holder.contentGeneration.value)
        assertEquals(PlaybackController.generation.value, holder.playerGeneration.value)

        SettingsStore.keepScreenOnInPlayer = false
        assertFalse(holder.keepScreenOn)
        SettingsStore.keepScreenOnInPlayer = true
        assertTrue(holder.keepScreenOn)

        MediaLibraryStore.addAll(listOf(LibraryMovie(uri = uri.toString(), name = "Фильм", addedAt = 10L)))
        holder.markPlayed(uri)
        assertTrue(MediaLibraryStore.movies.value.single().lastPlayedAt != null)

        holder.saveResumePosition(uri.toString(), 12_000L)
        assertEquals(12_000L, holder.resumePosition(uri.toString()))
        assertEquals(12_000L, holder.resumePosition(uri.toString(), "rev-2"))
        assertEquals(12_000L, holder.resumePosition(uri.toString(), "rev-2", "b".repeat(64)))

        holder.saveResumePosition(uri.toString(), 7_000L, "rev-2", "b".repeat(64))
        assertEquals(7_000L, SettingsStore.resumePosition(uri.toString(), "rev-2", "b".repeat(64)))

        val player = fakeExoPlayer()
        runBlocking { holder.applyRemoteState(player) }
        assertSame(player, remoteApplied)
    }

    @Test
    fun `settings holder persists settings clears chat and history and disconnects`() = runBlocking {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected)
        val holder = SettingsStateHolder(connection, repository)
        assertEquals(ConnectionStatus.Connected, holder.connectionStatus.value)

        holder.setAudioOffset(-120L)
        assertEquals(-120L, SettingsStore.audioOffsetMs)
        assertEquals(-120L, holder.audioOffsetMs)
        holder.setShowTextInNotifications(true)
        assertTrue(SettingsStore.showTextInNotifications)
        assertTrue(holder.showTextInNotifications)
        holder.setKeepScreenOnInPlayer(false)
        assertFalse(SettingsStore.keepScreenOnInPlayer)
        assertFalse(holder.keepScreenOnInPlayer)
        holder.setPowerSaving(false)
        assertFalse(SettingsStore.powerSaving)
        assertFalse(holder.powerSaving)
        holder.setPauseInBackground(true)
        assertTrue(SettingsStore.pauseInBackground)
        assertTrue(holder.pauseInBackground)

        repository.switchRoom("coverage-room")
        repository.send("Удалить")
        assertEquals(1, repository.messages.value.size)
        holder.clearMessages()
        assertTrue(repository.messages.value.isEmpty())

        RoomHistoryRepository.rememberAsync(payload(), peerName = "Аня", wasHost = true)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(1, RoomHistoryRepository.entries.value.size)
        holder.clearRooms()
        RoomHistoryRepository.awaitWritesForTests()
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())

        holder.disconnect()
        assertEquals(1, connection.closeRoomCalls)
    }

    private fun fakeExoPlayer(): ExoPlayer = Proxy.newProxyInstance(
        ExoPlayer::class.java.classLoader,
        arrayOf(ExoPlayer::class.java),
    ) { instance, method, args ->
        when (method.name) {
            "toString" -> "FakeExoPlayer"
            "hashCode" -> System.identityHashCode(instance)
            "equals" -> instance === args?.firstOrNull()
            else -> when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                Float::class.javaPrimitiveType -> 0f
                Double::class.javaPrimitiveType -> 0.0
                else -> null
            }
        }
    } as ExoPlayer

    private class PassThroughCipher : RoomHistoryCipher {
        override fun encrypt(plain: ByteArray): ByteArray = ByteArray(28) { 0x11 } + plain

        override fun decrypt(bytes: ByteArray): ByteArray = bytes.copyOfRange(28, bytes.size)

        override fun resetKey() = Unit
    }
}
