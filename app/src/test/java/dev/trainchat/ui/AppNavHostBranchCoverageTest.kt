package dev.trainchat.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.HistoryIssue
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.connect.JoinRequest
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.RoomHistoryCipher
import dev.trainchat.data.RoomHistoryIssue
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.media.LibraryMovie
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.Role
import dev.trainchat.ui.theme.TrainChatTheme
import java.io.File
import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** Navigation guards, callbacks, history banner, notification permission and join dialog coverage. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class AppNavHostBranchCoverageTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val application: Application get() = ApplicationProvider.getApplicationContext()
    private val cipher = PassThroughCipher()
    private lateinit var registry: RecordingRegistry

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    private class RecordingRegistry : ActivityResultRegistry() {
        data class Launch(
            val requestCode: Int,
            val contract: ActivityResultContract<*, *>,
            val input: Any?,
        )

        val launches = mutableListOf<Launch>()

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            launches += Launch(requestCode, contract, input)
        }
    }

    private class RegistryOwner(private val registry: ActivityResultRegistry) : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = registry
    }

    private val playerInstanceField = PlaybackController::class.java.getDeclaredField("instance").apply {
        isAccessible = true
    }

    @Before
    fun setUp() {
        AppGraph.resetForTests()
        playerInstanceField.set(null, coverageFakeExoPlayer())
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "chat-history").deleteRecursively()
        File(context.filesDir, "history.enc").delete()
        cleanupRoomHistoryFiles()
        MediaLibraryStore.resetForTests()
        MediaLibraryStore.init(context)
        MovieSelectionStore.clear()
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        AppGraph.init(context)
        registry = RecordingRegistry()
        shadowOf(application).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        // Non-notification scenarios opt out of the rationale dialog; permission tests reset it.
        SettingsStore.notificationPermissionAsked = true
        ShadowToast.reset()
    }

    @After
    fun tearDown() {
        resetPlayerState()
        AppGraph.resetForTests()
        PlaybackController.release()
        MediaLibraryStore.resetForTests()
        MovieSelectionStore.clear()
        cleanupRoomHistoryFiles()
        RoomHistoryRepository.resetForTests(PassThroughCipher())
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("trainchat_library", Context.MODE_PRIVATE).edit().clear().commit()
        File(context.filesDir, "chat-history").deleteRecursively()
        File(context.filesDir, "history.enc").delete()
    }

    private fun cleanupRoomHistoryFiles() {
        listOf("room_history.enc", "room_history.enc.bak", "room_history.enc.tmp", "room_history.enc.tmp.write")
            .forEach { File(context.filesDir, it).delete() }
    }

    private fun resetPlayerState() {
        PlaybackController.peek()?.let { player ->
            runCatching {
                player.clearMediaItems()
                player.playWhenReady = false
                player.setPlaybackSpeed(1f)
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun launchApp() {
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides RegistryOwner(registry)) {
                TrainChatTheme { AppNavHost() }
            }
        }
        compose.waitForIdle()
    }

    private fun clickText(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun clickPopupText(text: String) {
        compose.onNode(hasText(text) and hasAnyAncestor(isPopup())).performClick()
        compose.waitForIdle()
    }

    private fun openTab(label: String) {
        compose.onNodeWithContentDescription(label, useUnmergedTree = true).performClick()
        compose.waitForIdle()
    }

    private fun assertHome() {
        compose.onNodeWithText(str(R.string.home_tagline)).assertIsDisplayed()
    }

    private fun payload(pskByte: Int = 7) = PairingPayload(
        port = 5555,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { pskByte.toByte() }),
        displayName = "Зал",
        hostAddress = "127.0.0.1",
    )

    private fun activateRoom(payload: PairingPayload = payload()) {
        val lastPayloadField = ConnectionManager::class.java.getDeclaredField("_lastPayload").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (lastPayloadField.get(AppGraph.connection) as MutableStateFlow<PairingPayload?>).value = payload
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        runBlocking { AppGraph.chat.switchRoom(RoomId.of(payload)) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Suppress("UNCHECKED_CAST")
    private fun setChatIssue(issue: HistoryIssue?) {
        val historyField = ChatRepository::class.java.getDeclaredField("history").apply { isAccessible = true }
        val history = historyField.get(AppGraph.chat)
        val issueField = history.javaClass.getDeclaredField("_issue").apply { isAccessible = true }
        (issueField.get(history) as MutableStateFlow<HistoryIssue?>).value = issue
    }

    @Suppress("UNCHECKED_CAST")
    private fun setRoomIssue(issue: RoomHistoryIssue?) {
        val field = RoomHistoryRepository::class.java.getDeclaredField("_issue").apply { isAccessible = true }
        (field.get(null) as MutableStateFlow<RoomHistoryIssue?>).value = issue
    }

    private fun emitJoinRequest(peerName: String): JoinRequest {
        val request = JoinRequest(DeviceInfo(role = Role.GUEST, name = peerName))
        val approvalField = ConnectionManager::class.java.getDeclaredField("peerApproval").apply { isAccessible = true }
        val approval = approvalField.get(AppGraph.connection)

        @Suppress("UNCHECKED_CAST")
        val requestFlow = approval.javaClass.getDeclaredField("request").apply { isAccessible = true }
            .get(approval) as MutableStateFlow<JoinRequest?>
        requestFlow.value = request
        return request
    }

    private fun attachJoinDecision(request: JoinRequest): CompletableDeferred<Boolean> {
        val approvalField = ConnectionManager::class.java.getDeclaredField("peerApproval").apply { isAccessible = true }
        val approval = approvalField.get(AppGraph.connection)
        val pending = CompletableDeferred<Boolean>()
        approval.javaClass.getDeclaredField("pending").apply { isAccessible = true }.set(approval, pending)
        approval.javaClass.getDeclaredField("pendingRequest").apply { isAccessible = true }.set(approval, request)
        return pending
    }

    @Test
    fun `home start sheet navigates create and join and back returns home`() {
        launchApp()
        assertHome()

        clickText(str(R.string.common_start))
        clickText(str(R.string.common_create_room))
        compose.onNodeWithText(str(R.string.create_title)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        assertHome()

        clickText(str(R.string.common_start))
        clickText(str(R.string.common_join_room))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        assertHome()
    }

    @Test
    fun `home cards open library player and chat`() {
        launchApp()
        clickText(str(R.string.common_choose_movie))
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()

        openTab(str(R.string.common_home))
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        clickText(str(R.string.action_open_player))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        assertHome()

        clickText(str(R.string.common_chat))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        assertHome()
    }

    @Test
    fun `home open room and rooms watch chat callbacks navigate`() {
        launchApp()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Hosting)
        compose.waitForIdle()
        clickText(str(R.string.common_open_room))
        compose.onNodeWithText(str(R.string.rooms_subtitle)).assertIsDisplayed()

        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        clickText(str(R.string.common_watch))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithText(str(R.string.rooms_subtitle)).assertIsDisplayed()

        clickText(str(R.string.common_chat))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithText(str(R.string.rooms_subtitle)).assertIsDisplayed()
    }

    @Test
    fun `rooms idle buttons navigate create and join`() {
        launchApp()
        openTab(str(R.string.common_rooms))
        clickText(str(R.string.common_create_room))
        compose.onNodeWithText(str(R.string.create_title)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithText(str(R.string.rooms_subtitle)).assertIsDisplayed()

        clickText(str(R.string.common_join_room))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithText(str(R.string.rooms_subtitle)).assertIsDisplayed()
    }

    @Test
    fun `settings diagnostics opens and back returns to settings`() {
        launchApp()
        openTab(str(R.string.common_settings))
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(str(R.string.common_open_diagnostics)))
        compose.waitForIdle()
        clickText(str(R.string.common_open_diagnostics))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onAllNodesWithText(str(R.string.common_back)).assertCountEquals(0)
        compose.onNodeWithContentDescription(str(R.string.common_settings), useUnmergedTree = true).assertExists()
    }

    @Test
    fun `player menu fullscreen hides and restores history banner and opens settings`() {
        launchApp()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        clickText(str(R.string.action_open_player))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()

        setChatIssue(HistoryIssue.Read)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_history_read_error)).assertIsDisplayed()

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.waitForIdle()
        clickText(str(R.string.player_menu_fullscreen))
        compose.onAllNodesWithText(str(R.string.chat_history_read_error)).assertCountEquals(0)
        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.waitForIdle()
        clickText(str(R.string.player_menu_exit_fullscreen))
        compose.onNodeWithText(str(R.string.chat_history_read_error)).assertIsDisplayed()

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.waitForIdle()
        clickText(str(R.string.player_menu_settings))
        compose.onNodeWithText(str(R.string.settings_section_sound)).assertIsDisplayed()
    }

    @Test
    fun `player menu diagnostics and library navigate and diagnostics back returns to player`() {
        launchApp()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        clickText(str(R.string.action_open_player))

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.waitForIdle()
        clickText(str(R.string.common_diagnostics))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()

        compose.onNodeWithContentDescription(str(R.string.common_more)).performClick()
        compose.waitForIdle()
        clickPopupText(str(R.string.common_open_library))
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
        MediaLibraryStore.add(LibraryMovie("content://media/external/video/media/7", "Clip"))
        compose.onNodeWithText("Clip").assertIsDisplayed().performClick()
        compose.waitForIdle()
        clickText(str(R.string.common_back))
        // The first Back collapses the chat dock, the second leaves the player.
        compose.onNodeWithText(str(R.string.player_dock_open)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        assertHome()
    }

    @Test
    fun `player full chat opens chat and back returns to player`() {
        activateRoom()
        launchApp()
        clickText(str(R.string.action_open_player))
        compose.onNodeWithText(str(R.string.player_dock_expand)).performClick()
        compose.waitForIdle()
        clickText(str(R.string.player_open_full_chat))
        compose.onNodeWithText(str(R.string.chat_empty_title)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
    }

    @Test
    fun `library movie click opens player`() {
        launchApp()
        MediaLibraryStore.addAll(
            listOf(
                LibraryMovie(
                    uri = "content://media/external/video/media/1",
                    name = "Матрица",
                    addedAt = 100L,
                    sha256 = "a".repeat(64),
                    sizeBytes = 1_000_000L,
                    durationMs = 6_000_000L,
                ),
            ),
        )
        openTab(str(R.string.common_library))
        compose.onNodeWithText("Матрица").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
    }

    @Test
    fun `join connected card opens watch and chat and back returns home`() {
        launchApp()
        clickText(str(R.string.common_start))
        clickText(str(R.string.common_join_room))
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()

        clickText(str(R.string.common_watch))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithContentDescription(str(R.string.common_more)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()

        clickText(str(R.string.common_chat))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        compose.onNodeWithText(str(R.string.common_back)).assertIsDisplayed()
        clickText(str(R.string.common_back))
        assertHome()
    }

    @Test
    fun `notification open chat navigates when session is ready and consumes tick`() {
        activateRoom()
        assertTrue(AppGraph.isChatSessionReady())
        launchApp()
        AppGraph.requestOpenChat()
        compose.waitForIdle()
        assertEquals(0, AppGraph.openChatEvents.value)
        compose.onNodeWithText(str(R.string.chat_empty_title)).assertIsDisplayed()
    }

    @Test
    fun `notification open chat without session goes home and consumes tick`() {
        launchApp()
        openTab(str(R.string.common_library))
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()

        AppGraph.requestOpenChat()
        compose.waitForIdle()
        assertEquals(0, AppGraph.openChatEvents.value)
        assertFalse(AppGraph.pendingOpenChat.value)
        assertHome()

        AppGraph.requestOpenChat()
        compose.waitForIdle()
        assertEquals(0, AppGraph.openChatEvents.value)
        assertHome()
    }

    @Test
    fun `pending open chat opens chat when session is ready`() {
        activateRoom()
        launchApp()
        AppGraph.markPendingOpenChat(true)
        compose.waitForIdle()
        assertFalse(AppGraph.pendingOpenChat.value)
        compose.onNodeWithText(str(R.string.chat_empty_title)).assertIsDisplayed()
    }

    @Test
    fun `pending open chat clears and goes home when connection fails`() {
        launchApp()
        openTab(str(R.string.common_library))
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
        AppGraph.markPendingOpenChat(true)
        compose.waitForIdle()
        assertTrue("pending request waits while no terminal outcome arrived", AppGraph.pendingOpenChat.value)
        AppGraph.connection.setStatusForTest(ConnectionStatus.Failed)
        compose.waitForIdle()
        assertFalse(AppGraph.pendingOpenChat.value)
        assertHome()
    }

    @Test
    fun `session end on idle navigates home without toast and room closed shows toast and disconnects`() {
        launchApp()
        openTab(str(R.string.common_library))
        AppGraph.connection.setStatusForTest(ConnectionStatus.Hosting)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Idle)
        compose.waitForIdle()
        assertHome()
        assertNull(ShadowToast.getTextOfLatestToast())

        openTab(str(R.string.common_library))
        AppGraph.markPendingOpenChat(true)
        compose.waitForIdle()
        assertTrue(AppGraph.pendingOpenChat.value)
        AppGraph.connection.setStatusForTest(ConnectionStatus.RoomClosed)
        compose.waitForIdle()
        assertFalse(AppGraph.pendingOpenChat.value)
        assertHome()
        assertEquals(str(R.string.toast_room_closed), ShadowToast.getTextOfLatestToast())
        assertEquals(ConnectionStatus.Idle, AppGraph.connection.status.value)
    }

    @Test
    fun `failed session clears activity and stays on current root tab`() {
        launchApp()
        openTab(str(R.string.common_library))
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Failed)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
        assertNull(ShadowToast.getTextOfLatestToast())
        AppGraph.connection.setStatusForTest(ConnectionStatus.Idle)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.lib_empty_title)).assertIsDisplayed()
    }

    @Test
    fun `history status renders every chat and room issue and room retry clears save issue`() {
        launchApp()
        compose.onAllNodesWithText(str(R.string.chat_history_read_error)).assertCountEquals(0)

        setChatIssue(HistoryIssue.Read)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_history_read_error)).assertIsDisplayed()
        setChatIssue(HistoryIssue.Save)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_history_save_error)).assertIsDisplayed()
        setChatIssue(HistoryIssue.Switch)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_history_save_error)).assertIsDisplayed()
        setChatIssue(HistoryIssue.Clear)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_history_clear_error)).assertIsDisplayed()
        setChatIssue(null)
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_history_clear_error)).assertCountEquals(0)

        setRoomIssue(RoomHistoryIssue.Read)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.rooms_history_read_error)).assertIsDisplayed()
        setRoomIssue(RoomHistoryIssue.Save)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.rooms_history_save_error)).assertIsDisplayed()
        setRoomIssue(RoomHistoryIssue.Clear)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.rooms_history_clear_error)).assertIsDisplayed()

        setRoomIssue(RoomHistoryIssue.Save)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.rooms_history_save_error)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.action_retry)).performClick()
        RoomHistoryRepository.awaitWritesForTests()
        compose.waitForIdle()
        assertNull(RoomHistoryRepository.issue.value)
        compose.onAllNodesWithText(str(R.string.rooms_history_save_error)).assertCountEquals(0)
    }

    @Test
    fun `join request dialog approves and rejects the displayed request`() {
        val request = emitJoinRequest("Аня")
        launchApp()
        shadowOf(Looper.getMainLooper()).idle()
        val approved = attachJoinDecision(request)
        compose.onNodeWithText(str(R.string.dialog_join_request_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.dialog_join_request_message, "Аня")).assertIsDisplayed()
        clickText(str(R.string.action_approve))
        assertTrue(approved.isCompleted)
        assertEquals(true, approved.getCompleted())
        compose.onNodeWithText(str(R.string.action_reject)).assertIsDisplayed()
    }

    @Test
    fun `join request reject completes negative decision`() {
        val request = emitJoinRequest("Боря")
        launchApp()
        shadowOf(Looper.getMainLooper()).idle()
        val rejected = attachJoinDecision(request)
        compose.onNodeWithText(str(R.string.dialog_join_request_message, "Боря")).assertIsDisplayed()
        clickText(str(R.string.action_reject))
        assertTrue(rejected.isCompleted)
        assertEquals(false, rejected.getCompleted())
    }

    @Test
    fun `notification rationale accept launches permission and refreshes session notification`() {
        SettingsStore.notificationPermissionAsked = false
        launchApp()
        compose.onAllNodesWithText(str(R.string.notifications_permission_title)).assertCountEquals(0)

        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.notifications_permission_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.notifications_permission_body)).assertIsDisplayed()

        clickText(str(R.string.common_allow))
        assertTrue(SettingsStore.notificationPermissionAsked)
        compose.onAllNodesWithText(str(R.string.notifications_permission_title)).assertCountEquals(0)
        val launch = registry.launches.single { it.input == Manifest.permission.POST_NOTIFICATIONS }
        assertTrue(launch.contract is ActivityResultContracts.RequestPermission)

        val shadowApp = Shadows.shadowOf(application)
        shadowApp.clearStartedServices()
        registry.dispatchResult<Boolean>(launch.requestCode, true)
        compose.waitForIdle()
        assertTrue(
            "granted notification permission must refresh the session service",
            shadowApp.allStartedServices.any { it.component?.className == "dev.trainchat.service.ChatSyncService" },
        )
        compose.onAllNodesWithText(str(R.string.notifications_permission_denied)).assertCountEquals(0)
    }

    @Test
    fun `notification rationale cancel closes the dialog without recording a permission request`() {
        SettingsStore.notificationPermissionAsked = false
        launchApp()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.notifications_permission_title)).assertIsDisplayed()

        clickText(str(R.string.common_cancel))
        assertFalse(SettingsStore.notificationPermissionAsked)
        compose.onAllNodesWithText(str(R.string.notifications_permission_denied)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.notifications_permission_title)).assertCountEquals(0)
    }

    @Test
    fun `notification rationale is skipped when already asked or permission granted`() {
        SettingsStore.notificationPermissionAsked = true
        launchApp()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.notifications_permission_title)).assertCountEquals(0)

        SettingsStore.notificationPermissionAsked = false
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        AppGraph.connection.setStatusForTest(ConnectionStatus.Idle)
        compose.waitForIdle()
        AppGraph.connection.setStatusForTest(ConnectionStatus.Connected)
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.notifications_permission_title)).assertCountEquals(0)
    }

    private class PassThroughCipher : RoomHistoryCipher {
        override fun encrypt(plain: ByteArray): ByteArray = ByteArray(28) { 0x11 } + plain

        override fun decrypt(bytes: ByteArray): ByteArray = bytes.copyOfRange(28, bytes.size)

        override fun resetKey() = Unit
    }
}
