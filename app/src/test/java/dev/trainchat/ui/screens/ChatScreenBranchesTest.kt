package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.proto.Participant
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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

/** Branch coverage for ChatScreen: empty state, banners, status subtitles, send and disconnect. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class ChatScreenBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: SwitchableTransport
    private lateinit var repository: ChatRepository
    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    @Before
    fun setUp() {
        initCoverageUiEnvironment()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = SwitchableTransport(scope)
        repository = ChatRepository(transport = transport, scope = scope, expectedRoom = { "chat-screen-room" }).apply {
            start()
            runBlocking { switchRoom("chat-screen-room") }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        resetCoverageUiEnvironment()
    }

    private fun render(
        connection: FakeConnectionStateView = FakeConnectionStateView(status = ConnectionStatus.Connected),
        greetingAction: (suspend () -> Unit)? = null,
        onBack: () -> Unit = {},
    ) {
        val state = ChatStateStore(repository, connection, transport)
        compose.setContent {
            TrainChatTheme {
                ChatScreen(onBack = onBack, state = state, greetingAction = greetingAction)
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun `empty chat offers greeting action and back navigation`() {
        var greeted = false
        var backed = false
        render(greetingAction = { greeted = true }, onBack = { backed = true })

        compose.onNodeWithText(str(R.string.chat_empty_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.chat_send_greeting)).performClick()
        compose.waitForIdle()
        assertEquals("greeting action must be invoked", true, greeted)

        compose.onNodeWithText(str(R.string.common_back)).performClick()
        assertTrue("back action must be invoked", backed)
    }

    @Test
    fun `disconnected chat shows offline banner and not-connected subtitle`() {
        render(connection = FakeConnectionStateView(status = ConnectionStatus.Reconnecting))
        compose.onNodeWithText(str(R.string.chat_subtitle_not_connected)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.chat_reconnecting)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).assertIsNotEnabled()
    }

    @Test
    fun `group chat title and participants subtitle reflect roster size`() {
        val connection = FakeConnectionStateView(
            status = ConnectionStatus.Connected,
            peer = samplePeer("Аня"),
            participants = listOf(
                Participant(id = "me", name = "Я", isHost = true, ready = true),
                Participant(id = "a", name = "Аня", ready = true),
                Participant(id = "b", name = "Боря", ready = false),
            ),
        )
        render(connection = connection)
        compose.onNodeWithText(str(R.string.chat_room_title, 3)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.chat_subtitle_participants, 3)).assertIsDisplayed()
    }

    @Test
    fun `chat composer sends typed text into repository`() {
        render()
        compose.onNodeWithText(str(R.string.common_message)).performTextInput("Из экрана чата")
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).performClick()
        compose.waitForIdle()
        assertEquals("draft must be sent", "Из экрана чата", repository.messages.value.lastOrNull()?.text)
    }

    @Test
    fun `disconnect menu confirms room closure only on confirm`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected)
        render(connection = connection)
        compose.onNodeWithContentDescription(str(R.string.common_message_actions)).performClick()
        compose.onNodeWithText(str(R.string.common_disconnect_peer)).performClick()
        compose.onNodeWithText(str(R.string.common_confirm_disconnect_chat_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.common_confirm_disconnect_chat_title)).assertCountEquals(0)
        assertEquals("cancel must not close connection", 0, connection.closeRoomCalls)

        compose.onNodeWithContentDescription(str(R.string.common_message_actions)).performClick()
        compose.onNodeWithText(str(R.string.common_disconnect_peer)).performClick()
        compose.onNodeWithText(str(R.string.common_disconnect)).performClick()
        compose.waitForIdle()
        assertEquals("confirm must close connection", 1, connection.closeRoomCalls)
    }
}
