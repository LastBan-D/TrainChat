package dev.trainchat.ui.screens

import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.RoomHistoryEntry
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.mediaLibraryStore
import dev.trainchat.proto.Participant
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.sampleFailure
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.HomeStateHolder
import dev.trainchat.ui.state.LibraryStateHolder
import dev.trainchat.ui.state.RoomsStateHolder
import dev.trainchat.ui.state.SettingsStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch-focused Compose coverage for Rooms/Home/Settings/Library state machines. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class ScreensStateBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: SwitchableTransport
    private lateinit var repository: ChatRepository
    private val resources get() = ApplicationProvider.getApplicationContext<Context>().resources

    private fun str(id: Int) = resources.getString(id)

    @Before
    fun setUp() {
        initCoverageUiEnvironment()
        MovieSelectionStore.clear()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = SwitchableTransport(scope)
        repository = ChatRepository(
            transport = transport,
            scope = scope,
            expectedRoom = { "coverage-room" },
        ).apply {
            start()
            runBlocking { switchRoom("coverage-room") }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        MovieSelectionStore.clear()
        resetCoverageUiEnvironment()
    }

    private fun roomsState(
        connection: FakeConnectionStateView,
        history: List<RoomHistoryEntry> = emptyList(),
        onClear: () -> Unit = {},
    ) = RoomsStateHolder(connection, MutableStateFlow(history), onClear)

    private fun historyEntry(wasHost: Boolean, name: String, keyByte: Int = 9) = RoomHistoryEntry(
        id = "room-$wasHost-$name",
        peerName = if (wasHost) null else "Игорь",
        displayName = name,
        hostAddress = "192.168.1.10",
        port = 5555,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { keyByte.toByte() }),
        wifiSsid = null,
        wifiPassword = null,
        lastConnectedAt = System.currentTimeMillis() - 3_600_000L,
        wasHost = wasHost,
    )

    private fun scrollSettingsTo(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    @Test
    fun `rooms active connected host toggles readiness and offers watch and chat`() {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Connected,
            peer = samplePeer("Аня"),
            participants = listOf(
                Participant(id = "local", name = "Я", isHost = true, ready = false),
                Participant(id = "peer", name = "Аня", isHost = false, ready = true),
            ),
            isHost = true,
        )
        var watchOpened = false
        var chatOpened = false

        compose.setContent {
            TrainChatTheme {
                RoomsScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onOpenWatch = { watchOpened = true },
                    onOpenChat = { chatOpened = true },
                    state = roomsState(connection),
                )
            }
        }

        compose.onNodeWithText(str(R.string.rooms_you_host)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.rooms_ready)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.rooms_i_ready)).performClick()
        assertEquals("readiness toggle must invert current false state", true, connection.lastReadyRequest)
        compose.onNodeWithText(str(R.string.common_watch)).performClick()
        compose.onNodeWithText(str(R.string.common_chat)).performClick()
        assertTrue("watch action must be invoked", watchOpened)
        assertTrue("chat action must be invoked", chatOpened)
    }

    @Test
    fun `rooms active guest hosting without peer shows waiting state`() {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Hosting,
            isHost = false,
        )

        compose.setContent {
            TrainChatTheme {
                RoomsScreen(onCreateRoom = {}, onJoinRoom = {}, onOpenWatch = {}, onOpenChat = {}, state = roomsState(connection))
            }
        }

        compose.onNodeWithText(str(R.string.rooms_you_guest)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.rooms_waiting_participant)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_watch)).assertDoesNotExist()
        compose.onNodeWithText(str(R.string.common_chat)).assertDoesNotExist()
    }

    @Test
    fun `rooms failed status shows failure message and fallback without message`() {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Failed,
            failure = sampleFailure(ConnectionFailureKind.HANDSHAKE, "Неверный ключ"),
        )
        compose.setContent {
            TrainChatTheme {
                RoomsScreen(onCreateRoom = {}, onJoinRoom = {}, onOpenWatch = {}, onOpenChat = {}, state = roomsState(connection))
            }
        }
        compose.onNodeWithText(str(R.string.common_error_join_failed)).assertIsDisplayed()
        compose.onNodeWithText("Неверный ключ").assertIsDisplayed()

        connection.failure.value = null
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.rooms_error_fallback)).assertIsDisplayed()
        compose.onNodeWithText("Неверный ключ").assertDoesNotExist()
    }

    @Test
    fun `rooms close dialog cancels and confirms closing the room`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer())

        compose.setContent {
            TrainChatTheme {
                RoomsScreen(onCreateRoom = {}, onJoinRoom = {}, onOpenWatch = {}, onOpenChat = {}, state = roomsState(connection))
            }
        }
        compose.onNodeWithText(str(R.string.common_close)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_close_room_title)).assertExists()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_close_room_title)).assertDoesNotExist()
        assertEquals("cancel must not close room", 0, connection.closeRoomCalls)

        compose.onNodeWithText(str(R.string.common_close)).performClick()
        compose.waitForIdle()
        compose.onNode(
            hasText(str(R.string.common_close)) and hasAnyAncestor(isDialog()),
        ).performClick()
        compose.waitForIdle()
        assertEquals("confirm must close room", 1, connection.closeRoomCalls)
    }

    @Test
    fun `rooms history renders host and guest reconnect dialogs and clears history`() {
        val connection = FakeConnectionStateView()
        var cleared = false
        var createCalled = false
        val history = listOf(
            historyEntry(wasHost = true, name = "Зал", keyByte = 7),
            historyEntry(wasHost = false, name = "Кухня", keyByte = 11),
        )

        compose.setContent {
            TrainChatTheme {
                RoomsScreen(
                    onCreateRoom = { createCalled = true },
                    onJoinRoom = {},
                    onOpenWatch = {},
                    onOpenChat = {},
                    state = roomsState(connection, history, onClear = { cleared = true }),
                )
            }
        }
        compose.onNodeWithText(str(R.string.common_clear)).performClick()
        assertEquals(false, cleared)
        compose.onNode(hasText(str(R.string.common_clear)) and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
        assertTrue("clear history callback must run", cleared)

        compose.onNodeWithText("Зал").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_reconnect_title)).assertExists()
        compose.onNodeWithText(str(R.string.common_create)).performClick()
        compose.waitForIdle()
        assertTrue("host reconnect must open create room", createCalled)

        compose.onNodeWithText("Игорь").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_join)).performClick()
        compose.waitForIdle()
        assertEquals("guest reconnect must join saved payload", "Кухня", connection.joinedPayload?.displayName)
    }

    @Test
    fun `rooms empty history shows hint without clear action`() {
        compose.setContent {
            TrainChatTheme {
                RoomsScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onOpenWatch = {},
                    onOpenChat = {},
                    state = roomsState(FakeConnectionStateView()),
                )
            }
        }
        compose.onNodeWithText(str(R.string.rooms_empty_history)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_clear)).assertDoesNotExist()
        compose.onNodeWithText(str(R.string.common_create_room)).assertIsEnabled()
        compose.onNodeWithText(str(R.string.common_join_room)).assertIsEnabled()
    }

    @Test
    fun `home restore button appears only with saved session while idle`() {
        var restored = false
        val connection = FakeConnectionStateView()
        val holder = HomeStateHolder(connection, repository, MutableStateFlow(null), savedSessionUsable = { true })

        compose.setContent {
            TrainChatTheme {
                HomeScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onLibrary = {},
                    onRooms = {},
                    onWatch = {},
                    onOpenChat = {},
                    onRestoreSession = { restored = true },
                    state = holder,
                )
            }
        }
        compose.onNodeWithText(str(R.string.home_restore_session)).performClick()
        assertTrue("restore action must run", restored)

        connection.status.value = ConnectionStatus.Connecting
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.home_restore_session)).assertDoesNotExist()
    }

    @Test
    fun `home shows selected movie and switches to connected hero actions`() {
        MovieSelectionStore.select(Uri.parse("content://movie/1"), "Матрица", null, "rev1")
        var watchClicked = false
        var chatClicked = false
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer("Аня"))
        val holder = HomeStateHolder(connection, repository, MutableStateFlow(null), savedSessionUsable = { false })

        compose.setContent {
            TrainChatTheme {
                HomeScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onLibrary = {},
                    onRooms = {},
                    onWatch = { watchClicked = true },
                    onOpenChat = { chatClicked = true },
                    onRestoreSession = {},
                    state = holder,
                )
            }
        }
        compose.onNodeWithText(str(R.string.home_now_watching)).assertIsDisplayed()
        compose.onNodeWithText("Матрица").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_watch)).performScrollTo()
        compose.onNodeWithText(str(R.string.common_watch)).performClick()
        assertTrue("watch click must propagate", watchClicked)
        compose.onNodeWithText(str(R.string.common_chat)).performClick()
        assertTrue("chat click must propagate", chatClicked)

        connection.status.value = ConnectionStatus.Idle
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_start)).assertIsEnabled()
    }

    @Test
    fun `settings shows details and toggles all switches with persisted state`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected)
        val holder = SettingsStateHolder(connection, repository)
        compose.setContent { TrainChatTheme { SettingsScreen(onDiagnostics = {}, state = holder) } }

        scrollSettingsTo(str(R.string.common_details))
        compose.onNodeWithText(str(R.string.common_details)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_hide)).assertIsDisplayed()

        scrollSettingsTo(str(R.string.settings_show_text_title))
        compose.onNodeWithText(str(R.string.settings_show_text_title)).assertIsOff().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.settings_show_text_title)).assertIsOn()
        assertEquals(true, SettingsStore.showTextInNotifications)

        scrollSettingsTo(str(R.string.settings_keep_awake_title))
        compose.onNodeWithText(str(R.string.settings_keep_awake_title)).assertIsOn().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.settings_keep_awake_title)).assertIsOff()
        assertEquals(false, SettingsStore.keepScreenOnInPlayer)

        scrollSettingsTo(str(R.string.settings_power_saving_title))
        compose.onNodeWithText(str(R.string.settings_power_saving_title)).assertIsOn().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.settings_power_saving_title)).assertIsOff()
        assertEquals(false, SettingsStore.powerSaving)

        scrollSettingsTo(str(R.string.settings_pause_background_title))
        compose.onNodeWithText(str(R.string.settings_pause_background_title)).assertIsOff().performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.settings_pause_background_title)).assertIsOn()
        assertEquals(true, SettingsStore.pauseInBackground)
    }

    @Test
    fun `settings shows clear and disconnect actions only while connected`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected)
        val holder = SettingsStateHolder(connection, repository)
        compose.setContent { TrainChatTheme { SettingsScreen(onDiagnostics = {}, state = holder) } }

        scrollSettingsTo(str(R.string.common_clear_messages))
        compose.onNodeWithText(str(R.string.common_clear_messages)).assertIsDisplayed()
        scrollSettingsTo(str(R.string.common_clear_rooms))
        compose.onNodeWithText(str(R.string.common_clear_rooms)).assertIsDisplayed()
        scrollSettingsTo(str(R.string.common_disconnect_peer))
        compose.onNodeWithText(str(R.string.common_disconnect_peer)).assertIsDisplayed()

        connection.status.value = ConnectionStatus.Idle
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.common_disconnect_peer)).assertCountEquals(0)
    }

    @Test
    fun `settings disconnect confirmation cancels and confirms closing the room`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected)
        val holder = SettingsStateHolder(connection, repository)
        compose.setContent { TrainChatTheme { SettingsScreen(onDiagnostics = {}, state = holder) } }

        scrollSettingsTo(str(R.string.common_disconnect_peer))
        compose.onNodeWithText(str(R.string.common_disconnect_peer)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_disconnect_title)).assertExists()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_disconnect_title)).assertDoesNotExist()
        assertEquals("cancel must not disconnect", 0, connection.closeRoomCalls)

        compose.onNodeWithText(str(R.string.common_disconnect_peer)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_disconnect)).performClick()
        compose.waitForIdle()
        assertEquals("disconnect must call closeRoom", 1, connection.closeRoomCalls)
    }

    @Test
    fun `library shows empty state and search reset`() {
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })
        compose.setContent { TrainChatTheme { LibraryScreen(onOpenPlayer = {}, state = holder) } }

        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.lib_search_hint)).performTextInput("отсутствует")
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_search_no_results)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_search_reset)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
    }

    @Test
    fun `library renders list and grid with recent and access lost movies`() {
        var openedPlayer = false
        val movies = listOf(
            LibraryMovie(
                uri = "content://media/external/video/media/1",
                name = "Матрица",
                addedAt = 100L,
                lastPlayedAt = 500L,
                sha256 = "aaa",
                accessLost = false,
                sizeBytes = 1_000_000L,
                durationMs = 6_000_000L,
            ),
            LibraryMovie(
                uri = "content://movie/2",
                name = "Призрак",
                addedAt = 200L,
                sha256 = "bbb",
                accessLost = true,
            ),
        )
        mediaLibraryStore.addAll(movies)
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })

        compose.setContent { TrainChatTheme { LibraryScreen(onOpenPlayer = { openedPlayer = true }, state = holder) } }
        compose.onNodeWithText("Матрица").assertIsDisplayed()
        compose.onNodeWithText("Призрак").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.lib_recent)).assertCountEquals(1)
        compose.onAllNodesWithText(str(R.string.lib_error_movie_access)).assertCountEquals(1)
        compose.onNodeWithContentDescription(str(R.string.lib_cd_as_grid)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.lib_cd_as_list)).assertIsDisplayed()
        compose.onNodeWithText("Матрица").performClick()
        compose.waitForIdle()
        assertTrue("movie click must open the player", openedPlayer)
    }

    @Test
    fun `library search filters movies by case insensitive name`() {
        mediaLibraryStore.addAll(listOf(LibraryMovie(uri = "content://movie/3", name = "Терминатор", addedAt = 10L)))
        val holder = LibraryStateHolder(FakeConnectionStateView(), {}, {}, { _, _ -> })

        compose.setContent { TrainChatTheme { LibraryScreen(onOpenPlayer = {}, state = holder) } }
        compose.onNodeWithText(str(R.string.lib_search_hint)).performTextInput("терм")
        compose.waitForIdle()
        compose.onNodeWithText("Терминатор").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.lib_no_videos)).assertDoesNotExist()
    }

    @Test
    fun `settings clear history dialog cancels without clearing`() {
        runBlocking { repository.send("Не удалять") }
        assertEquals(1, repository.messages.value.size)
        val holder = SettingsStateHolder(FakeConnectionStateView(), repository)
        compose.setContent { TrainChatTheme { SettingsScreen(onDiagnostics = {}, state = holder) } }

        scrollSettingsTo(str(R.string.common_clear_messages))
        compose.onNodeWithText(str(R.string.common_clear_messages)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_clear_history_title)).assertExists()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.dialog_clear_history_title)).assertCountEquals(0)
        assertEquals(listOf("Не удалять"), repository.messages.value.map { it.text })
    }
}
