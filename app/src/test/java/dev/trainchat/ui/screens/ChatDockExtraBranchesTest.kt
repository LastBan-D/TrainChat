package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.PagedMessageStore
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.data.SettingsStore
import dev.trainchat.test.ChatUiPagedStore
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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

/** Extra ChatDock branches: expanded list items, older paging, draft reset and send failure. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
class ChatDockExtraBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: SwitchableTransport
    private lateinit var repository: ChatRepository
    private var idSeq = 0

    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    @Before
    fun setUp() {
        SettingsStore.init(ApplicationProvider.getApplicationContext())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = SwitchableTransport(scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun createRepository(
        store: PagedMessageStore? = null,
        switchRoom: Boolean = true,
        expectedRoom: () -> String? = { ROOM },
        olderPageGate: (suspend () -> Unit)? = null,
    ): ChatRepository = ChatRepository(
        transport = transport,
        scope = scope,
        newId = { "dock-${idSeq++}" },
        store = store,
        isConnected = { true },
        expectedRoom = expectedRoom,
        storageDispatcher = Dispatchers.Unconfined,
        olderPageGate = olderPageGate,
    ).also { repo ->
        repo.start()
        if (switchRoom) runBlocking { repo.switchRoom(ROOM) }
    }

    private fun render(
        state: ChatDockState = ChatDockState.Half,
        unread: Int = 0,
        connected: Boolean = true,
        fixedMessages: List<ChatMessage>? = null,
        onStateChange: (ChatDockState) -> Unit = {},
        onOpenFull: () -> Unit = {},
    ) {
        val repo = repository
        compose.setContent {
            TrainChatTheme {
                if (fixedMessages != null) {
                    ChatDock(
                        messages = fixedMessages,
                        unread = unread,
                        state = state,
                        connected = connected,
                        onStateChange = onStateChange,
                        onOpenFull = onOpenFull,
                        repository = repo,
                    )
                } else {
                    val messages by repo.messages.collectAsState()
                    ChatDock(
                        messages = messages,
                        unread = unread,
                        state = state,
                        connected = connected,
                        onStateChange = onStateChange,
                        onOpenFull = onOpenFull,
                        repository = repo,
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun message(
        id: String,
        text: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        sentAtMillis: Long = 1_000L,
        senderName: String? = null,
        imageBase64: String? = null,
        isSystem: Boolean = false,
        reactions: Map<String, Int> = emptyMap(),
    ) = ChatMessage(
        id = id,
        text = text,
        sentAtMillis = sentAtMillis,
        isMine = isMine,
        status = status,
        senderName = senderName,
        imageBase64 = imageBase64,
        isSystem = isSystem,
        reactions = reactions,
    )

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `peek dock open chat button and zero unread title`() {
        repository = createRepository()
        var opened = false
        render(state = ChatDockState.Peek, onOpenFull = { opened = true })
        compose.onNodeWithText(str(R.string.common_chat)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.player_dock_expand)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.player_open_chat)).performClick()
        assertTrue("peek open chat button must propagate", opened)
    }

    @Test
    fun `expanded dock renders system sender reaction and photo fallback items`() {
        repository = createRepository()
        val messages = listOf(
            message("sys", "Системное событие", isSystem = true),
            message("in", "Привет", isMine = false, senderName = "Аня", reactions = mapOf("👍" to 2)),
            message("photo", "", isMine = true, status = MessageStatus.Sent, imageBase64 = "Zm9v"),
        )
        render(state = ChatDockState.Full, fixedMessages = messages)
        compose.onNodeWithText("Системное событие").assertIsDisplayed()
        compose.onNodeWithText("Аня").assertIsDisplayed()
        compose.onNodeWithText("Привет").assertIsDisplayed()
        compose.onNodeWithText("👍 2").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_photo)).assertCountEquals(1)
    }

    @Test
    fun `compact composer preserves a 48dp touch target in a short landscape panel`() {
        repository = createRepository()
        compose.setContent {
            TrainChatTheme {
                Box(Modifier.width(800.dp).height(96.dp)) {
                    ChatDock(
                        messages = emptyList(),
                        unread = 0,
                        state = ChatDockState.Full,
                        connected = true,
                        onStateChange = {},
                        onOpenFull = {},
                        repository = repository,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun `switching room clears typed draft in expanded dock`() {
        var expected = ROOM
        repository = createRepository(expectedRoom = { expected })
        render(state = ChatDockState.Half)
        compose.onNode(hasSetTextAction()).performTextInput("Черновик")
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_send)).assertIsDisplayed()

        expected = "dock-room-b"
        runBlocking { repository.switchRoom("dock-room-b") }
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_send)).assertIsNotEnabled()
    }

    @Test
    fun `load older button loads previous messages in expanded dock`() {
        val store = ChatUiPagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("old-1", "Старое сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 1_000L),
                message("cur-1", "Текущее сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(
                    message("cur-1", "Текущее сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
                ),
                oldestCursor = 5_000L,
                hasOlder = true,
                totalCount = 2,
            )
        }
        repository = createRepository(store)
        render(state = ChatDockState.Full)
        compose.onNodeWithText(str(R.string.chat_load_older)).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { repository.messages.value.size == 2 }
        compose.waitForIdle()
        compose.onNodeWithText("Старое сообщение").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.chat_load_older)).assertCountEquals(0)
    }

    @Test
    fun `older page error shows retry and successful retry loads older messages`() {
        val store = ChatUiPagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("old-1", "Старое сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 1_000L),
                message("cur-1", "Текущее сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(
                    message("cur-1", "Текущее сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
                ),
                oldestCursor = 5_000L,
                hasOlder = true,
                totalCount = 2,
            )
            loadOlderOutcome = HistoryLoad.Error
        }
        repository = createRepository(store)
        render(state = ChatDockState.Full)
        compose.onNodeWithText(str(R.string.chat_load_older)).performClick()
        waitForText(str(R.string.chat_older_history_error))
        compose.onNodeWithText(str(R.string.chat_older_history_error)).assertIsDisplayed()

        store.loadOlderOutcome = null
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { repository.messages.value.size == 2 }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_older_history_error)).assertCountEquals(0)
        compose.onNodeWithText("Старое сообщение").assertIsDisplayed()
    }

    @Test
    fun `loading older page shows loading text until page resolves`() {
        val gate = CompletableDeferred<Unit>()
        val store = ChatUiPagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("old-1", "Старое сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 1_000L),
                message("cur-1", "Текущее сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(
                    message("cur-1", "Текущее сообщение", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
                ),
                oldestCursor = 5_000L,
                hasOlder = true,
                totalCount = 2,
            )
        }
        repository = createRepository(store, olderPageGate = { gate.await() })
        render(state = ChatDockState.Full)
        val job = scope.launch { repository.loadOlder() }
        waitForText(str(R.string.chat_loading_older))
        compose.onNodeWithText(str(R.string.chat_loading_older)).assertIsDisplayed()

        gate.complete(Unit)
        compose.waitUntil(timeoutMillis = 5_000) { repository.messages.value.size == 2 }
        runBlocking { job.join() }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_loading_older)).assertCountEquals(0)
    }

    @Test
    fun `not ready repository shows save error and editing draft clears it`() {
        repository = createRepository(switchRoom = false)
        render(state = ChatDockState.Half, connected = true)
        compose.onNode(hasSetTextAction()).performTextInput("Не отправится")
        compose.onNodeWithContentDescription(str(R.string.common_send)).performClick()
        waitForText(str(R.string.chat_send_failed))
        compose.onNodeWithText(str(R.string.chat_send_failed)).assertIsDisplayed()
        assertTrue("not ready repository must not store message", repository.messages.value.isEmpty())

        compose.onNode(hasSetTextAction()).performTextInput("!")
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(str(R.string.chat_send_failed)).fetchSemanticsNodes().isEmpty()
        }
        compose.onAllNodesWithText(str(R.string.chat_send_failed)).assertCountEquals(0)
    }

    @Test
    fun `transport failure displays status and retries the stored message`() {
        repository = createRepository()
        render(state = ChatDockState.Half, connected = true)
        compose.onNode(hasSetTextAction()).performTextInput("Не отправится")
        compose.onNodeWithContentDescription(str(R.string.common_send)).performClick()
        waitForText(str(R.string.chat_state_failed))

        val failed = repository.messages.value.single()
        assertEquals(MessageStatus.Failed, failed.status)
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        waitForText(str(R.string.chat_state_failed))
        waitForText(str(R.string.chat_resend_failed))
        compose.onAllNodesWithText(str(R.string.chat_resend_failed)).assertCountEquals(1)
        assertEquals(failed.id, repository.messages.value.single().id)
        assertEquals(MessageStatus.Failed, repository.messages.value.single().status)
    }

    @Test
    fun `dock can page forward and return to the latest messages`() {
        val store = ChatUiPagedStore().apply {
            rooms[ROOM] = MutableList(260) { index ->
                message("m$index", "Message $index", isMine = true, status = MessageStatus.Sent, sentAtMillis = index.toLong())
            }
        }
        repository = createRepository(store)
        runBlocking { repeat(3) { assertTrue(repository.loadOlder()) } }
        render(state = ChatDockState.Full)

        assertEquals("m209", repository.messages.value.last().id)
        compose.onNodeWithText(str(R.string.chat_load_newer)).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { repository.messages.value.lastOrNull()?.id == "m259" }
        compose.onAllNodesWithText(str(R.string.chat_jump_to_latest)).assertCountEquals(0)

        runBlocking { assertTrue(repository.loadOlder()) }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_jump_to_latest)).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { repository.messages.value.size == 50 }
        assertEquals("m259", repository.messages.value.last().id)
    }

    private companion object {
        const val ROOM = "dock-room"
    }
}
