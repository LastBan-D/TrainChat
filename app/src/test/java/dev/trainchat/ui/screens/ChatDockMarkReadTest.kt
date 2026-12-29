package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.RoomIncomingEvent
import dev.trainchat.chat.RoomTransport
import dev.trainchat.data.SettingsStore
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ChatDockMarkReadTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: FakeTransport
    private lateinit var repository: ChatRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        SettingsStore.init(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = FakeTransport()
        repository = ChatRepository(transport = transport, scope = scope)
        repository.start()
        runBlocking { repository.switchRoom("room-1") }
        runBlocking {
            transport.deliver(
                ChatMessageWire(
                    id = "incoming-1",
                    text = "incoming",
                    sentAtMillis = 500L,
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            withTimeout(5_000) { repository.unread.first { it == 1 } }
        }
        assertEquals(1, repository.unread.value)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `dock marks incoming read only when expanded and resumed`() {
        val dockState = mutableStateOf(ChatDockState.Peek)
        val height = mutableStateOf(180.dp)
        composeTestRule.setContent {
            val messages by repository.messages.collectAsState()
            val unread by repository.unread.collectAsState()
            TrainChatTheme {
                ChatDock(
                    modifier = androidx.compose.ui.Modifier.height(height.value),
                    messages = messages,
                    unread = unread,
                    state = dockState.value,
                    connected = true,
                    onStateChange = {},
                    onOpenFull = {},
                    repository = repository,
                )
            }
        }
        composeTestRule.waitForIdle()
        assertEquals("peek dock must not mark messages read", 1, repository.unread.value)

        composeTestRule.runOnIdle { dockState.value = ChatDockState.Half }
        composeTestRule.waitForIdle()
        assertEquals(1, repository.unread.value)
        assertEquals(false, transport.sentRead.isCompleted)
        composeTestRule.runOnIdle { height.value = 300.dp }
        composeTestRule.waitForIdle()
        composeTestRule.waitUntil(timeoutMillis = 5_000) { repository.unread.value == 0 }
        assertEquals(0, repository.unread.value)
    }

    @Test
    fun `dock preview uses localized photo label when photo has no caption`() {
        val photo = ChatMessage(
            id = "photo-1",
            text = "",
            sentAtMillis = 1L,
            isMine = false,
            status = MessageStatus.Delivered,
            imageBase64 = "Zm9v",
        )
        composeTestRule.setContent {
            TrainChatTheme {
                ChatDock(
                    messages = listOf(photo),
                    unread = 1,
                    state = ChatDockState.Peek,
                    connected = true,
                    onStateChange = {},
                    onOpenFull = {},
                    repository = repository,
                )
            }
        }

        composeTestRule.onNodeWithText("Фото").assertIsDisplayed()
    }

    @Test
    fun readReceiptSurvivesUnreadCountChange() {
        transport.holdRead = true
        composeTestRule.setContent {
            val messages by repository.messages.collectAsState()
            MarkReadWhenResumed(messages, repository, visible = true)
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000) { repository.unread.value == 0 }
        composeTestRule.waitForIdle()
        transport.allowSend.complete(Unit)
        composeTestRule.waitUntil(timeoutMillis = 5_000) { transport.sentRead.isCompleted }
        assertEquals("incoming-1", runBlocking { transport.sentRead.await() })
    }

    private class FakeTransport : RoomTransport {
        private val incomingFlow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
        private val eventFlow = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 64)
        override val incoming = incomingFlow.asSharedFlow()
        override val incomingEvents = eventFlow.asSharedFlow()

        suspend fun deliver(message: Message) {
            incomingFlow.emit(message)
            eventFlow.emit(RoomIncomingEvent(null, message))
        }

        var holdRead = false
        val allowSend = CompletableDeferred<Unit>()
        val sentRead = CompletableDeferred<String>()

        override suspend fun send(message: Message) {
            if (message is ChatAck && message.read) {
                if (holdRead) allowSend.await()
                sentRead.complete(message.id)
            }
        }
    }
}
