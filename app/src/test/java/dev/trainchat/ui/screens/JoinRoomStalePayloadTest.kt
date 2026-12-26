package dev.trainchat.ui.screens

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.connect.SessionHistory
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.SettingsStore
import dev.trainchat.ui.state.JoinStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import java.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class JoinRoomStalePayloadTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private val managers = mutableListOf<ConnectionManager>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        SettingsStore.init(context)
    }

    @After
    fun tearDown() {
        managers.forEach { runCatching { it.disconnect() } }
        managers.clear()
    }

    private fun payload() = PairingPayload(
        port = 8988,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
        displayName = "Host",
        wifiSsid = "TrainChat-test",
        wifiPassword = "password1",
        hostAddress = "192.168.43.1",
    )

    private fun connectionWithStalePayload(status: ConnectionStatus): ConnectionManager {
        // Cancelled scope: join() still records _lastPayload synchronously, while
        // the attempt coroutine never runs or advances the status.
        val scope = CoroutineScope(SupervisorJob()).apply { cancel() }
        val connection = ConnectionManager(
            context = context,
            scope = scope,
            deviceName = "UI test",
            transport = SwitchableTransport(scope),
            sessionHistory = SessionHistory.None,
        )
        connection.join(payload())
        connection.setStatusForTest(status)
        managers += connection
        return connection
    }

    @Test
    fun `closed room hides stale last payload network label`() {
        val connection = connectionWithStalePayload(ConnectionStatus.RoomClosed)
        composeTestRule.setContent {
            TrainChatTheme {
                JoinRoomScreen(
                    onBack = {},
                    onOpenChat = {},
                    onOpenWatch = {},
                    state = JoinStateHolder(connection),
                )
            }
        }

        composeTestRule.onAllNodesWithText("Комната с локальной точкой доступа Wi-Fi").assertCountEquals(0)
        composeTestRule.onAllNodesWithText("Общая Wi-Fi-сеть").assertCountEquals(0)
    }

    @Test
    fun `failed current join keeps its payload for retry`() {
        val connection = connectionWithStalePayload(ConnectionStatus.Failed)
        composeTestRule.setContent {
            TrainChatTheme {
                JoinRoomScreen(
                    onBack = {},
                    onOpenChat = {},
                    onOpenWatch = {},
                    state = JoinStateHolder(connection),
                )
            }
        }

        composeTestRule.onNodeWithText("Комната с локальной точкой доступа Wi-Fi").assertExists()
    }
}
