package dev.trainchat.ui.screens

import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.BuildConfig
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.RoomHistoryCipher
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.state.SettingsStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import dev.trainchat.update.GithubReleaseChecker
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Extra SettingsScreen branches: slider, crypto hide, clear dialogs, update results and footer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class SettingsScreenExtraBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var scope: CoroutineScope
    private lateinit var repository: ChatRepository
    private var originalFactory: ((URL) -> HttpURLConnection)? = null

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        initCoverageUiEnvironment()
        SettingsStore.audioOffsetMs = 0L
        RoomHistoryRepository.resetForTests(FakeCipher())
        deleteRoomHistoryFiles()
        RoomHistoryRepository.init(context)
        originalFactory = GithubReleaseChecker.connectionFactory
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        repository = ChatRepository(
            transport = SwitchableTransport(scope),
            scope = scope,
            expectedRoom = { "settings-room" },
        ).apply {
            start()
            runBlocking { switchRoom("settings-room") }
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        originalFactory?.let { GithubReleaseChecker.connectionFactory = it }
        RoomHistoryRepository.resetForTests(FakeCipher())
        deleteRoomHistoryFiles()
        resetCoverageUiEnvironment()
    }

    private fun deleteRoomHistoryFiles() {
        listOf("room_history.enc", "room_history.enc.bak", "room_history.enc.tmp", "room_history.enc.tmp.write")
            .forEach { File(context.filesDir, it).delete() }
    }

    private fun render(
        connection: FakeConnectionStateView = FakeConnectionStateView(),
        onDiagnostics: () -> Unit = {},
    ) {
        val holder = SettingsStateHolder(connection, repository)
        compose.setContent {
            TrainChatTheme {
                SettingsScreen(onDiagnostics = onDiagnostics, state = holder)
            }
        }
        compose.waitForIdle()
    }

    private fun scrollTo(text: String) {
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text))
        compose.waitForIdle()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test
    fun `audio offset slider updates displayed value and persists on finish`() {
        render()
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
            .performSemanticsAction(SemanticsActions.SetProgress) { setProgress -> setProgress(250f) }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.format_milliseconds, 250L)).assertIsDisplayed()
        assertEquals("slider finish must persist audio offset", 250L, SettingsStore.audioOffsetMs)
    }

    @Test
    fun `crypto details can be expanded and collapsed again`() {
        render()
        scrollTo(str(R.string.settings_crypto_title))
        compose.onNodeWithText(str(R.string.common_details)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.settings_crypto_body)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_hide)).assertIsDisplayed()

        compose.onNodeWithText(str(R.string.common_hide)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.settings_crypto_body)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_details)).assertIsDisplayed()
    }

    @Test
    fun `disconnect action follows active non failed connection states`() {
        val connection = FakeConnectionStateView(status = ConnectionStatus.Failed)
        render(connection)
        scrollTo(str(R.string.common_clear_rooms))
        compose.onAllNodesWithText(str(R.string.common_disconnect_peer)).assertCountEquals(0)

        connection.status.value = ConnectionStatus.RoomClosed
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.common_disconnect_peer)).assertCountEquals(0)

        connection.status.value = ConnectionStatus.Hosting
        compose.waitForIdle()
        scrollTo(str(R.string.common_disconnect_peer))
        compose.onNodeWithText(str(R.string.common_disconnect_peer)).assertIsDisplayed()
    }

    @Test
    fun `clear messages confirm clears repository and closes dialog`() {
        runBlocking { repository.send("Стереть") }
        assertEquals(1, repository.messages.value.size)
        render()
        scrollTo(str(R.string.common_clear_messages))
        compose.onNodeWithText(str(R.string.common_clear_messages)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_clear_history_title)).assertIsDisplayed()

        compose.onNode(
            hasText(str(R.string.common_clear)) and hasAnyAncestor(isDialog()),
        ).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { repository.messages.value.isEmpty() }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.dialog_clear_history_title)).assertCountEquals(0)
    }

    @Test
    fun `clear rooms dialog cancel keeps entries and confirm clears them`() {
        val payload = PairingPayload(
            port = 8988,
            pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { 9 }),
            displayName = "Кухня",
            hostAddress = "192.168.1.10",
        )
        RoomHistoryRepository.rememberAsync(payload, "Игорь", wasHost = false)
        runBlocking {
            withTimeout(5_000) { RoomHistoryRepository.entries.first { it.isNotEmpty() } }
        }
        render()
        scrollTo(str(R.string.common_clear_rooms))
        compose.onNodeWithText(str(R.string.common_clear_rooms)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.dialog_clear_rooms_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_cancel)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.dialog_clear_rooms_title)).assertCountEquals(0)
        assertEquals("cancel must keep room history", 1, RoomHistoryRepository.entries.value.size)

        compose.onNodeWithText(str(R.string.common_clear_rooms)).performClick()
        compose.waitForIdle()
        compose.onNode(
            hasText(str(R.string.common_clear)) and hasAnyAncestor(isDialog()),
        ).performClick()
        compose.waitUntil(timeoutMillis = 5_000) { RoomHistoryRepository.entries.value.isEmpty() }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.dialog_clear_rooms_title)).assertCountEquals(0)
    }

    @Test
    fun `update available shows version opens release page and renders footer`() {
        GithubReleaseChecker.connectionFactory = {
            FakeHttpConnection(
                it,
                statusCode = 200,
                payload = """{"tag_name":"v9.9.9","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v9.9.9"}""",
            )
        }
        render()
        scrollTo(str(R.string.settings_check_update))
        compose.onNodeWithText(str(R.string.settings_check_update)).performClick()
        waitForText(str(R.string.settings_update_available, "9.9.9"))
        compose.onNodeWithText(str(R.string.settings_update_available, "9.9.9")).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.settings_open_release)).performClick()

        compose.activityRule.scenario.onActivity { activity ->
            val intent = shadowOf(activity).nextStartedActivity
            assertNotNull("release page intent must be started", intent)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("https://github.com/LastBan-D/TrainChat/releases/tag/v9.9.9", intent.dataString)
        }

        scrollTo(str(R.string.settings_footer, BuildConfig.VERSION_NAME))
        compose.onNodeWithText(str(R.string.settings_footer, BuildConfig.VERSION_NAME)).assertIsDisplayed()
    }

    @Test
    fun `update up to date shows latest version without release link`() {
        GithubReleaseChecker.connectionFactory = {
            FakeHttpConnection(
                it,
                statusCode = 200,
                payload = """{"tag_name":"v1.0.0","html_url":"https://github.com/LastBan-D/TrainChat/releases/tag/v1.0.0"}""",
            )
        }
        render()
        scrollTo(str(R.string.settings_check_update))
        compose.onNodeWithText(str(R.string.settings_check_update)).performClick()
        waitForText(str(R.string.settings_update_current, "1.0.0"))
        compose.onNodeWithText(str(R.string.settings_update_current, "1.0.0")).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.settings_open_release)).assertCountEquals(0)
    }

    @Test
    fun `update failures show localized messages for network invalid response and outage`() {
        var code = 404
        var payload = ""
        GithubReleaseChecker.connectionFactory = { FakeHttpConnection(it, code, payload) }
        render()
        scrollTo(str(R.string.settings_check_update))

        compose.onNodeWithText(str(R.string.settings_check_update)).performClick()
        waitForText(str(R.string.settings_update_failed))
        compose.onNodeWithText(str(R.string.settings_update_failed)).assertIsDisplayed()

        waitForText(str(R.string.settings_check_update))
        code = 200
        payload = "not json"
        compose.onNodeWithText(str(R.string.settings_check_update)).performClick()
        waitForText(str(R.string.settings_update_invalid_response))
        compose.onNodeWithText(str(R.string.settings_update_invalid_response)).assertIsDisplayed()

        waitForText(str(R.string.settings_check_update))
        code = 429
        payload = ""
        compose.onNodeWithText(str(R.string.settings_check_update)).performClick()
        waitForText(str(R.string.settings_update_service_unavailable))
        compose.onNodeWithText(str(R.string.settings_update_service_unavailable)).assertIsDisplayed()
    }

    @Test
    fun `diagnostics button invokes callback`() {
        var diagnostics = false
        render(onDiagnostics = { diagnostics = true })
        scrollTo(str(R.string.common_open_diagnostics))
        compose.onNodeWithText(str(R.string.common_open_diagnostics)).performClick()
        assertTrue("diagnostics callback must run", diagnostics)
    }

    private class FakeHttpConnection(
        url: URL,
        private val statusCode: Int,
        private val payload: String,
    ) : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = statusCode
        override fun getInputStream() = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
    }

    private class FakeCipher : RoomHistoryCipher {
        override fun encrypt(plain: ByteArray): ByteArray =
            ByteArray(28) { 0x5A } + plain.map { (it.toInt() xor 0x5A).toByte() }

        override fun decrypt(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty() || bytes[0] != 0x5A.toByte()) {
                throw AEADBadTagException("wrong key")
            }
            return bytes.copyOfRange(28, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = false

        override fun resetKey() = Unit
    }
}
