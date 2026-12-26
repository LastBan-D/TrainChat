package dev.trainchat.ui.util

import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.createComposeRule
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.HistoryIssue
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.ui.theme.TrainChatTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** History visibility depends on expected room match and switch/read issues. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ChatHistoryVisibilityCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private val expectedRoom = MutableStateFlow("room")
    private lateinit var scope: CoroutineScope
    private lateinit var repository: ChatRepository

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        repository = ChatRepository(
            transport = SwitchableTransport(scope),
            scope = scope,
            expectedRoom = { expectedRoom.value },
        ).apply { start() }
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun setIssue(issue: HistoryIssue?) {
        val historyField = ChatRepository::class.java.getDeclaredField("history").apply { isAccessible = true }
        val history = historyField.get(repository)
        val issueField = history.javaClass.getDeclaredField("_issue").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (issueField.get(history) as MutableStateFlow<HistoryIssue?>).value = issue
    }

    private fun renderVisible(): () -> Boolean {
        var visible = false
        compose.setContent {
            TrainChatTheme {
                val shown = canShowChatHistory(repository, expectedRoom)
                SideEffect { visible = shown }
            }
        }
        compose.waitForIdle()
        return { visible }
    }

    @Test
    fun `history is hidden without room and shown only for ready active room`() {
        val visible = renderVisible()
        assertFalse("no history room must hide chat", visible())

        runBlocking { repository.switchRoom("room") }
        compose.waitForIdle()
        assertTrue("ready room history must be visible", visible())

        expectedRoom.value = "other"
        compose.waitForIdle()
        assertFalse("a new request must hide the old room immediately", visible())
        expectedRoom.value = "room"
        compose.waitForIdle()
        assertTrue(visible())

        setIssue(HistoryIssue.Switch)
        compose.waitForIdle()
        assertFalse("switch issue must hide chat history", visible())

        setIssue(HistoryIssue.Save)
        compose.waitForIdle()
        assertTrue("save issue still shows loaded history", visible())

        setIssue(null)
        runBlocking { repository.switchRoom("other") }
        compose.waitForIdle()
        assertFalse("foreign room must hide chat history", visible())
    }
}
