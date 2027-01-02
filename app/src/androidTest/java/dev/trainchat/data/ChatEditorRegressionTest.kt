package dev.trainchat.data

import android.content.ContextWrapper
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.state.ChatStateStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatEditorRegressionTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun emojiBoundary() {
        val value = mutableStateOf("")
        compose.setContent {
            MaterialTheme {
                dev.trainchat.ui.screens.ChatComposer(value.value, { value.value = it })
            }
        }
        val fits = "a".repeat(4094) + "🙂"
        compose.onNode(hasSetTextAction()).performTextReplacement(fits)
        compose.runOnIdle { check(value.value == fits) }
        compose.onNode(hasSetTextAction()).performTextReplacement("a".repeat(4095) + "🙂")
        compose.runOnIdle {
            check(value.value == "a".repeat(4095))
        }
    }

    @Test
    fun editWindow() {
        // createComposeRule() (v2) owns the test thread's coroutine dispatcher.
        // Blocking it with runBlocking deadlocks Compose idle/virtual-time waits.
        val directory = File(instrumentation.targetContext.cacheDir, "review-edit-window")
        directory.deleteRecursively()
        directory.mkdirs()
        val fixtureRoot = File(directory, "files").apply { mkdirs() }
        val context = wrapper(fixtureRoot)
        val roomId = "retained-pages"
        val messageCount = 201
        val writer = EncryptedMessageStore(context)
        var index = 0
        while (index < messageCount) {
            val end = minOf(index + 50, messageCount)
            check(
                writer.upsertMessages(
                    roomId,
                    (index until end).map { messageFor(it) },
                ),
            )
            index = end
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = SwitchableTransport(scope)
        val repository = ChatRepository(
            transport = object : dev.trainchat.chat.RoomTransport by transport {
                override suspend fun send(message: dev.trainchat.proto.Message) = Unit
            },
            scope = scope,
            store = EncryptedMessageStore(context),
            isConnected = { true },
            currentPeerKey = { "guest|fixture" },
            storageDispatcher = Dispatchers.IO,
            localId = "local",
            localName = "Local",
        )
        val connection = ConnectionManager(context, scope, "Diagnostic fixture", transport)
        val screenState = ChatStateStore(repository, connection, transport)

        try {
            repository.start()
            scope.launch { repository.switchRoom(roomId) }
            compose.waitUntil(timeoutMillis = 15_000) { repository.historyRoom.value == roomId }
            compose.setContent {
                MaterialTheme {
                    ChatScreen(onBack = {}, state = screenState)
                }
            }
            val ctx = instrumentation.targetContext
            compose.waitUntil(timeoutMillis = 15000) { repository.messages.value.lastOrNull()?.id == "diag-200" }
            compose.waitForIdle()
            compose.onNode(hasSetTextAction()).performTextReplacement("Draft before edit")
            openMessage198()
            compose.onNodeWithText(ctx.getString(R.string.common_edit)).performClick()
            compose.onNodeWithContentDescription(ctx.getString(R.string.common_apply_edit)).assertExists()
            compose.onNode(hasSetTextAction()).assertTextContains(messageFor(198).text)
            compose.onNodeWithContentDescription(ctx.getString(R.string.common_close_banner)).performClick()
            compose.onNode(hasSetTextAction()).assertTextContains("Draft before edit")
            openMessage198()
            compose.onNodeWithText(ctx.getString(R.string.common_edit)).performClick()
            compose.onNode(hasSetTextAction()).performTextReplacement("Edited text only")
            compose.waitForIdle()
            // Trigger paging independently of IME resizing and LazyColumn auto-scroll.
            // Keep the actual Compose editor mounted while its target leaves the window.
            val paging = scope.launch {
                repeat(3) { repository.loadOlder() }
            }
            compose.waitUntil(timeoutMillis = 30_000) { paging.isCompleted }
            compose.waitForIdle()
            check(repository.messages.value.none { it.id == "diag-198" })
            compose.onNodeWithContentDescription(ctx.getString(R.string.common_apply_edit)).performClick()
            compose.waitUntil(timeoutMillis = 10000) {
                compose.onAllNodes(hasSetTextAction() and androidx.compose.ui.test.hasText("Draft before edit"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            check(repository.totalCount.value == messageCount)
            val latest = EncryptedMessageStore(context).openRoom(roomId, 50)
            check(latest is dev.trainchat.chat.HistoryLoad.Loaded)
            val edited = latest.messages.single { it.text == "Edited text only" }
            check(edited.id == "diag-198")
            check(edited.recipientKey == "guest|fixture")
        } finally {
            repository.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    private fun openMessage198() {
        val list = compose.onNode(hasScrollToIndexAction())
        val row = compose.onNodeWithText("Synthetic diagnostic message 198", substring = true)
        // ChatScroll can move to the bottom on a later layout frame. Only click once,
        // after the target survives another frame and the IME has settled.
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 15_000) {
            if (!row.isDisplayed()) list.performScrollToKey("diag-198")
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            row.isDisplayed()
        }
        row.assertIsDisplayed().performClick()
    }

    private fun wrapper(fixtureRoot: File): ContextWrapper = object : ContextWrapper(instrumentation.targetContext) {
        override fun getFilesDir(): File = fixtureRoot
    }

    private fun messageFor(index: Int): ChatMessage = ChatMessage(
        id = "diag-$index",
        text = "Synthetic diagnostic message $index ".repeat(5),
        sentAtMillis = 1_700_000_000_000L + index,
        isMine = index % 2 == 0,
        recipientKey = if (index % 2 == 0) "guest|fixture" else null,
        status = MessageStatus.Read,
    )
}
