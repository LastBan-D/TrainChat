package dev.trainchat.ui

import android.content.Context
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.connect.SessionHistory
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.SettingsStore
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.theme.TrainChatTheme
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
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
class ChatGreetingTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun doubleTapGreetingWhileCommitIsBlockedPersistsOneMessage() {
        val transport = SwitchableTransport(scope)
        val repository = ChatRepository(
            transport = transport,
            scope = scope,
            expectedRoom = { "greeting-room" },
        ).apply {
            start()
            runBlocking { switchRoom("greeting-room") }
        }
        val connection = ConnectionManager(
            context = context,
            scope = scope,
            deviceName = "Greeting test",
            transport = transport,
            localDeviceId = "greeting-test-device",
            sessionHistory = SessionHistory.None,
        )
        connection.setStatusForTest(ConnectionStatus.Connected)
        val state = ChatStateStore(repository, connection, transport)

        val inFlight = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var actionCalls = 0
        composeTestRule.setContent {
            TrainChatTheme {
                ChatScreen(
                    onBack = {},
                    state = state,
                    greetingAction = {
                        actionCalls += 1
                        inFlight.complete(Unit)
                        release.await()
                    },
                )
            }
        }

        val greeting = context.getString(R.string.chat_send_greeting)
        composeTestRule.onNodeWithText(greeting).performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000) { inFlight.isCompleted }
        composeTestRule.waitForIdle()

        // A second tap while the first greeting is still in flight is blocked
        // both by the disabled button and by the in-flight guard.
        composeTestRule.onNodeWithText(greeting).assertIsNotEnabled()
        composeTestRule.onNodeWithText(greeting).performTouchInput { click() }
        composeTestRule.waitForIdle()
        assertEquals(1, actionCalls)

        release.complete(Unit)
        composeTestRule.waitUntil(timeoutMillis = 5_000) { actionCalls == 1 }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(greeting).assertIsEnabled()
        assertEquals(1, actionCalls)
    }
}
