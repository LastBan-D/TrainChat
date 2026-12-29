package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.data.RoomHistoryEntry
import dev.trainchat.proto.Participant
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.RoomsStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Extra RoomsScreen branches: readiness states, closed status and broken history entries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
class RoomsScreenExtraBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private fun roomsState(
        connection: FakeConnectionStateView,
        history: List<RoomHistoryEntry> = emptyList(),
    ) = RoomsStateHolder(connection, MutableStateFlow(history), {})

    private fun render(
        connection: FakeConnectionStateView,
        history: List<RoomHistoryEntry> = emptyList(),
        onCreateRoom: () -> Unit = {},
        onJoinRoom: () -> Unit = {},
    ) {
        compose.setContent {
            TrainChatTheme {
                RoomsScreen(
                    onCreateRoom = onCreateRoom,
                    onJoinRoom = onJoinRoom,
                    onOpenWatch = {},
                    onOpenChat = {},
                    state = roomsState(connection, history),
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `connected active room shows not ready participant and toggles ready local off`() {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Connected,
            peer = samplePeer("Аня"),
            participants = listOf(
                Participant(id = "local", name = "Я", isHost = true, ready = true),
                Participant(id = "peer", name = "Аня", ready = false),
            ),
            isHost = true,
        )
        render(connection)
        compose.onNodeWithText(str(R.string.rooms_not_ready)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.rooms_ready)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.rooms_i_not_ready)).performClick()
        assertEquals("ready local toggle must request false", false, connection.lastReadyRequest)
    }

    @Test
    fun `hosting with others hides watch and chat and handles missing local participant`() {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Hosting,
            peer = null,
            participants = listOf(Participant(id = "peer", name = "Аня", ready = false)),
            isHost = false,
        )
        render(connection)
        compose.onNodeWithText(str(R.string.rooms_waiting_participant)).assertIsDisplayed()
        compose.onNodeWithText("Аня").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.rooms_i_ready)).performClick()
        assertEquals("missing local participant must be treated as not ready", true, connection.lastReadyRequest)
        compose.onAllNodesWithText(str(R.string.common_watch)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.common_chat)).assertCountEquals(0)

        compose.onNodeWithText(str(R.string.common_close)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_close_room_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        assertEquals("cancel must not close room", 0, connection.closeRoomCalls)

        connection.participants.value = listOf(
            Participant(id = "peer", name = "Аня", ready = false),
            Participant(id = "local", name = "Я", ready = true),
        )
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.rooms_i_not_ready)).assertIsDisplayed()

        connection.participants.value = listOf(Participant(id = "local", name = "Я", isHost = true, ready = false))
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.rooms_i_ready)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.rooms_i_not_ready)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_close)).assertIsDisplayed()
    }

    @Test
    fun `broken guest history entry rebuilds payload by display name and allows cancel`() {
        val entry = RoomHistoryEntry(
            id = "broken-guest",
            peerName = null,
            displayName = "Тихая комната",
            hostAddress = "192.168.1.10",
            port = 8988,
            pskBase64 = "!!!",
            wifiSsid = null,
            wifiPassword = null,
            lastConnectedAt = System.currentTimeMillis() - 1_000L,
            wasHost = false,
        )
        val connection = FakeConnectionStateView()
        render(connection, history = listOf(entry))
        compose.onNodeWithText(str(R.string.common_clear)).performClick()
        compose.onNodeWithText(str(R.string.dialog_clear_rooms_message)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.onNodeWithText(str(R.string.rooms_reconnect_hint)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.rooms_was_guest), substring = true).assertIsDisplayed()
        compose.onAllNodesWithText("#", substring = true).assertCountEquals(0)

        compose.onNodeWithText("Тихая комната").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_reconnect_title)).assertIsDisplayed()
        val expectedText = str(R.string.rooms_reconnect_guest, "Тихая комната", "")
        compose.onNodeWithText(expectedText).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.dialog_reconnect_title)).assertCountEquals(0)
        assertNull("cancel must not reconnect", connection.joinedPayload)

        compose.onNodeWithText("Тихая комната").performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.common_join)).performClick()
        compose.waitForIdle()
        assertNotNull("guest reconnect must join saved payload", connection.joinedPayload)
        assertEquals("Тихая комната", connection.joinedPayload?.displayName)
    }

    @Test
    fun `room closed status shows create and join actions without failed card`() {
        var created = false
        var joined = false
        val connection = FakeConnectionStateView(status = ConnectionStatus.RoomClosed)
        render(
            connection,
            onCreateRoom = { created = true },
            onJoinRoom = { joined = true },
        )
        compose.onNodeWithText(str(R.string.common_create_room)).performClick()
        compose.onNodeWithText(str(R.string.common_join_room)).performClick()
        assertEquals(true, created)
        assertEquals(true, joined)
        compose.onAllNodesWithText(str(R.string.common_error_join_failed)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_create_room)).assertIsEnabled()
    }
}
