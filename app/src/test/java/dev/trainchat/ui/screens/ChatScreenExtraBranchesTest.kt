package dev.trainchat.ui.screens

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.PagedMessageStore
import dev.trainchat.chat.RoomIncomingEvent
import dev.trainchat.chat.RoomTransport
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.proto.Message
import dev.trainchat.proto.Typing
import dev.trainchat.ui.FakeConnectionStateView
import dev.trainchat.ui.initCoverageUiEnvironment
import dev.trainchat.ui.resetCoverageUiEnvironment
import dev.trainchat.ui.samplePeer
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.theme.TrainChatTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Extra ChatScreen branches: paging, editing, message actions, media picker and lifecycle cleanup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru-w800dp-h1600dp")
@Suppress("DEPRECATION")
class ChatScreenExtraBranchesTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var scope: CoroutineScope
    private lateinit var transport: ScriptedTransport
    private lateinit var stateTransport: SwitchableTransport
    private lateinit var repository: ChatRepository
    private var idSeq = 0
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun str(id: Int, vararg args: Any) = context.getString(id, *args)

    @Before
    fun setUp() {
        initCoverageUiEnvironment()
        context.getSystemService(ClipboardManager::class.java)?.clearPrimaryClip()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        transport = ScriptedTransport()
        stateTransport = SwitchableTransport(scope)
    }

    @After
    fun tearDown() {
        scope.cancel()
        context.getSystemService(ClipboardManager::class.java)?.clearPrimaryClip()
        resetCoverageUiEnvironment()
    }

    private fun createRepository(
        store: PagedMessageStore? = null,
        expectedRoom: () -> String? = { ROOM },
    ): ChatRepository = ChatRepository(
        transport = transport,
        scope = scope,
        clock = { System.currentTimeMillis() },
        newId = { "ui-${idSeq++}" },
        store = store,
        isConnected = { true },
        expectedRoom = expectedRoom,
        storageDispatcher = Dispatchers.Unconfined,
        imageDispatcher = Dispatchers.Unconfined,
        imageValidator = { true },
    ).also { repo ->
        repo.start()
        runBlocking { repo.switchRoom(ROOM) }
    }

    private fun render(
        connection: FakeConnectionStateView = FakeConnectionStateView(status = ConnectionStatus.Connected, peer = samplePeer()),
        greetingAction: (suspend () -> Unit)? = null,
    ) {
        val state = ChatStateStore(repository, connection, stateTransport)
        compose.setContent {
            TrainChatTheme {
                ChatScreen(onBack = {}, state = state, greetingAction = greetingAction)
            }
        }
        compose.waitForIdle()
    }

    private fun message(
        id: String,
        text: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        sentAtMillis: Long = System.currentTimeMillis(),
        senderName: String? = "Аня",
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

    private fun openMessageMenu(text: String) {
        compose.onNode(hasText(text) and hasClickAction()).performTouchInput { longClick() }
        compose.waitForIdle()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun waitForRepository(condition: () -> Boolean) {
        compose.waitUntil(timeoutMillis = 5_000) { condition() }
    }

    @Test
    fun `default title falls back to chat and peer name replaces it without subtitle`() {
        repository = createRepository()
        val connection = FakeConnectionStateView(status = ConnectionStatus.Connected)
        render(connection)
        compose.onNodeWithText(str(R.string.common_chat)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.chat_subtitle_not_connected)).assertCountEquals(0)

        connection.peer.value = samplePeer("Аня")
        compose.waitForIdle()
        compose.onNodeWithText("Аня").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_chat)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.chat_subtitle_participants, 1)).assertCountEquals(0)
    }

    @Test
    fun `non reconnecting disconnect shows no connection banner and hides greeting`() {
        repository = createRepository()
        render(connection = FakeConnectionStateView(status = ConnectionStatus.Failed, peer = samplePeer()))
        compose.onNodeWithText(str(R.string.chat_no_connection)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.chat_reconnecting)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.chat_subtitle_not_connected)).assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.chat_send_greeting)).assertCountEquals(0)
    }

    @Test
    fun `greeting button without callback sends the greeting text`() {
        repository = createRepository()
        render(connection = FakeConnectionStateView(status = ConnectionStatus.Connected))
        compose.onNodeWithText(str(R.string.chat_send_greeting)).performClick()
        compose.waitForIdle()
        assertEquals("Привет!", repository.messages.value.lastOrNull()?.text)
        compose.onNodeWithText("Привет!").assertIsDisplayed()
    }

    @Test
    fun `greeting send failure shows snackbar and keeps chat empty`() {
        val store = PagedStore().apply { failWrites = true }
        repository = createRepository(store = store)
        render(connection = FakeConnectionStateView(status = ConnectionStatus.Connected))
        compose.onNodeWithText(str(R.string.chat_send_greeting)).performClick()
        waitForText(str(R.string.chat_send_failed))
        compose.onNodeWithText(str(R.string.chat_send_failed)).assertIsDisplayed()
        assertTrue("failed greeting must not create a message", repository.messages.value.isEmpty())
    }

    @Test
    fun `peer typing event is shown in subtitle until typing stops`() {
        repository = createRepository()
        render()
        runBlocking { transport.deliver(Typing(active = true, senderId = "peer", senderName = "Аня")) }
        waitForText(str(R.string.chat_subtitle_typing))
        compose.onNodeWithText(str(R.string.chat_subtitle_typing)).assertIsDisplayed()

        runBlocking { transport.deliver(Typing(active = false, senderId = "peer", senderName = "Аня")) }
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(str(R.string.chat_subtitle_typing)).fetchSemanticsNodes().isEmpty()
        }
    }

    @Test
    fun `older history error offers retry and successful retry prepends older messages`() {
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("old-1", "Старое 1", isMine = true, status = MessageStatus.Sent, sentAtMillis = 1_000L),
                message("old-2", "Старое 2", isMine = true, status = MessageStatus.Sent, sentAtMillis = 2_000L),
                message("cur-1", "Текущее 1", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
                message("cur-2", "Текущее 2", isMine = true, status = MessageStatus.Sent, sentAtMillis = 6_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(
                    message("cur-1", "Текущее 1", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
                    message("cur-2", "Текущее 2", isMine = true, status = MessageStatus.Sent, sentAtMillis = 6_000L),
                ),
                oldestCursor = 5_000L,
                hasOlder = true,
                totalCount = 4,
            )
            loadOlderOutcome = HistoryLoad.Error
        }
        repository = createRepository(store)
        render()

        waitForText(str(R.string.chat_older_history_error))
        compose.onNodeWithText(str(R.string.chat_older_history_error)).assertIsDisplayed()
        assertTrue("failed page must keep only current window", repository.messages.value.none { it.id == "old-1" })

        store.loadOlderOutcome = null
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        waitForRepository { repository.messages.value.size == 4 }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_older_history_error)).assertCountEquals(0)
        assertTrue("older message must be prepended", repository.messages.value.any { it.id == "old-1" })
    }

    @Test
    fun `older history loads automatically when initial page reports older messages`() {
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("old-1", "Старое 1", isMine = true, status = MessageStatus.Sent, sentAtMillis = 1_000L),
                message("cur-1", "Текущее 1", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
            )
            openOutcome = HistoryLoad.Loaded(
                messages = listOf(
                    message("cur-1", "Текущее 1", isMine = true, status = MessageStatus.Sent, sentAtMillis = 5_000L),
                ),
                oldestCursor = 5_000L,
                hasOlder = true,
                totalCount = 2,
            )
        }
        repository = createRepository(store)
        render()
        waitForRepository { repository.messages.value.size == 2 }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_older_history_error)).assertCountEquals(0)
        assertTrue("older message must load without manual action", repository.messages.value.any { it.id == "old-1" })
    }

    @Test
    fun `editing own message updates repository and clears the editing banner`() {
        repository = createRepository()
        runBlocking { repository.send("Исходное") }
        render()
        openMessageMenu("Исходное")
        compose.onNodeWithText(str(R.string.common_edit)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_editing_label)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_apply_edit)).assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextReplacement("Исправленное")
        compose.onNodeWithContentDescription(str(R.string.common_apply_edit)).performClick()
        waitForRepository { repository.messages.value.single().text == "Исправленное" }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_editing_label)).assertCountEquals(0)
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).assertIsDisplayed()
    }

    @Test
    fun `closing editing banner clears draft and leaves message untouched`() {
        repository = createRepository()
        runBlocking { repository.send("Без правки") }
        render()
        openMessageMenu("Без правки")
        compose.onNodeWithText(str(R.string.common_edit)).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription(str(R.string.common_close_banner)).performClick()
        compose.waitForIdle()

        compose.onAllNodesWithText(str(R.string.chat_editing_label)).assertCountEquals(0)
        assertEquals("Без правки", repository.messages.value.single().text)
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).assertIsNotEnabled()
    }

    @Test
    fun `edit failure snackbar retries successfully when transport recovers`() {
        repository = createRepository()
        runBlocking { repository.send("Черновик") }
        transport.failSend = true
        render()
        openMessageMenu("Черновик")
        compose.onNodeWithText(str(R.string.common_edit)).performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).performTextReplacement("Правка")
        compose.onNodeWithContentDescription(str(R.string.common_apply_edit)).performClick()

        waitForText(str(R.string.chat_edit_failed))
        assertEquals("failed edit must not change message", "Черновик", repository.messages.value.single().text)
        compose.onNodeWithText(str(R.string.chat_editing_label)).assertIsDisplayed()

        transport.failSend = false
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        waitForRepository { repository.messages.value.single().text == "Правка" }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_editing_label)).assertCountEquals(0)
    }

    @Test
    fun `send failure keeps draft and shows snackbar`() {
        val store = PagedStore().apply { failWrites = true }
        repository = createRepository(store)
        render()
        compose.onNode(hasSetTextAction()).performTextInput("Не уйдёт")
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).performClick()

        waitForText(str(R.string.chat_send_failed))
        assertTrue("failed send must not append message", repository.messages.value.isEmpty())
        compose.onNode(hasSetTextAction()).assertTextContains("Не уйдёт")
    }

    @Test
    fun `reaction failure offers retry and applies reaction after transport recovers`() {
        repository = createRepository()
        runBlocking { repository.send("Реакция") }
        transport.failSend = true
        render()
        openMessageMenu("Реакция")
        compose.onNodeWithText("👍").performClick()
        waitForText(str(R.string.chat_reaction_failed))
        assertTrue("failed reaction must be rolled back", repository.messages.value.single().reactions.isEmpty())

        transport.failSend = false
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        waitForRepository { repository.messages.value.single().reactions["👍"] == 1 }
        compose.waitForIdle()
        compose.onNodeWithText("👍 1").assertIsDisplayed()
    }

    @Test
    fun `delete failure retries and removes own message after transport recovers`() {
        repository = createRepository()
        runBlocking { repository.send("Удаляемое") }
        transport.failSend = true
        render()
        openMessageMenu("Удаляемое")
        compose.onNodeWithText(str(R.string.common_delete)).performClick()
        compose.waitForIdle()
        compose.onNode(
            hasText(str(R.string.common_delete)) and hasAnyAncestor(isDialog()),
        ).performClick()
        waitForText(str(R.string.chat_delete_failed))
        assertTrue("failed delete must keep message", repository.messages.value.any { it.text == "Удаляемое" })

        transport.failSend = false
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        waitForRepository { repository.messages.value.isEmpty() }
        compose.waitForIdle()
        compose.onAllNodesWithText("Удаляемое").assertCountEquals(0)
    }

    @Test
    fun `deleting incoming replied message clears stale reply banner while other messages remain`() {
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("in-1", "Чужое", sentAtMillis = 1_000L),
                message("in-2", "Остаётся", sentAtMillis = 2_000L),
            )
        }
        repository = createRepository(store)
        render()
        openMessageMenu("Чужое")
        compose.onNodeWithText(str(R.string.common_reply)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_reply_banner)).assertIsDisplayed()

        openMessageMenu("Чужое")
        compose.onNodeWithText(str(R.string.common_delete)).performClick()
        compose.waitForIdle()
        compose.onNode(
            hasText(str(R.string.common_delete)) and hasAnyAncestor(isDialog()),
        ).performClick()
        waitForRepository { repository.messages.value.none { it.id == "in-1" } }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_reply_banner)).assertCountEquals(0)
        compose.onNodeWithText("Остаётся").assertIsDisplayed()
    }

    @Test
    fun `retry failed own message succeeds and clears failed status`() {
        repository = createRepository()
        transport.failSend = true
        val failed = runBlocking { repository.send("Неотправленное") }
        assertEquals(MessageStatus.Failed, failed?.status)
        transport.failSend = false
        render()
        compose.onNodeWithText(str(R.string.chat_status_not_sent)).assertIsDisplayed()
        openMessageMenu("Неотправленное")
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        waitForRepository { repository.messages.value.single().status == MessageStatus.Sent }
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_status_not_sent)).assertCountEquals(0)
    }

    @Test
    fun `copy clears clipboard when screen lifecycle stops`() {
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(message("in-1", "Копировать меня", sentAtMillis = 1_000L))
        }
        repository = createRepository(store)
        render()
        openMessageMenu("Копировать меня")
        compose.onNodeWithText(str(R.string.common_copy)).performClick()
        compose.waitForIdle()
        val manager = context.getSystemService(ClipboardManager::class.java)
        assertNotNull(manager?.primaryClip)
        assertEquals("Копировать меня", manager?.primaryClip?.getItemAt(0)?.text?.toString())

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        assertNull("clipboard must be cleared on ON_STOP", manager?.primaryClip)
    }

    @Test
    fun `reply banner can be dismissed with close action`() {
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(message("in-1", "Первое", sentAtMillis = 1_000L))
        }
        repository = createRepository(store)
        render()
        openMessageMenu("Первое")
        compose.onNodeWithText(str(R.string.common_reply)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_reply_banner)).assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_close_banner)).performClick()
        compose.waitForIdle()
        compose.onAllNodesWithText(str(R.string.chat_reply_banner)).assertCountEquals(0)
    }

    @Test
    fun `switching room clears draft reply and editing state`() {
        var expected = ROOM
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("own-1", "Моё A", isMine = true, status = MessageStatus.Sent, sentAtMillis = 1_000L),
                message("in-1", "Чужое A", sentAtMillis = 2_000L),
            )
            rooms["room-b"] = mutableListOf(message("in-b", "Чужое B", sentAtMillis = 3_000L))
        }
        repository = createRepository(store, expectedRoom = { expected })
        render()
        compose.onNode(hasSetTextAction()).performTextInput("Черновик")
        openMessageMenu("Чужое A")
        compose.onNodeWithText(str(R.string.common_reply)).performClick()
        compose.waitForIdle()
        openMessageMenu("Моё A")
        compose.onNodeWithText(str(R.string.common_edit)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.chat_reply_banner)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.chat_editing_label)).assertIsDisplayed()

        expected = "room-b"
        runBlocking { repository.switchRoom("room-b") }
        compose.waitForIdle()
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText("Чужое B").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithText(str(R.string.chat_reply_banner)).assertCountEquals(0)
        compose.onAllNodesWithText(str(R.string.chat_editing_label)).assertCountEquals(0)
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).assertIsNotEnabled()
    }

    @Test
    fun `photo picker success sends image with caption and clears draft`() {
        repository = createRepository()
        render()
        compose.onNode(hasSetTextAction()).performTextInput("Подпись")
        compose.onNodeWithContentDescription(str(R.string.common_message_attachment)).performClick()
        compose.waitForIdle()

        val file = writeTestJpeg("picked.jpg")
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).peekNextStartedActivityForResult()
            assertNotNull("photo picker must be launched", started)
            shadowOf(activity).receiveResult(
                started.intent,
                Activity.RESULT_OK,
                Intent().setData(Uri.fromFile(file)),
            )
        }
        waitForRepository { repository.messages.value.any { it.imageBase64 != null } }
        compose.waitForIdle()
        val sent = repository.messages.value.single()
        assertEquals("Подпись", sent.text)
        assertTrue(sent.imageBase64!!.isNotEmpty())
        compose.onNodeWithText("Подпись").assertIsDisplayed()
        compose.onNodeWithContentDescription(str(R.string.common_send_message)).assertIsNotEnabled()
    }

    @Test
    fun `photo picker invalid image shows photo failure snackbar and sends nothing`() {
        repository = createRepository()
        render()
        compose.onNodeWithContentDescription(str(R.string.common_message_attachment)).performClick()
        compose.waitForIdle()
        val missing = Uri.fromFile(File(context.cacheDir, "missing-photo.jpg"))
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).peekNextStartedActivityForResult()
            assertNotNull("photo picker must be launched", started)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(missing))
        }
        waitForText(str(R.string.chat_photo_failed))
        compose.onNodeWithText(str(R.string.chat_photo_failed)).assertIsDisplayed()
        assertTrue("failed photo must not append a message", repository.messages.value.isEmpty())
    }

    @Test
    fun `photo send failure shows send failure snackbar`() {
        val store = PagedStore().apply { failWrites = true }
        repository = createRepository(store)
        render()
        compose.onNodeWithContentDescription(str(R.string.common_message_attachment)).performClick()
        compose.waitForIdle()
        val file = writeTestJpeg("blocked.jpg")
        compose.activityRule.scenario.onActivity { activity ->
            val started = shadowOf(activity).peekNextStartedActivityForResult()
            assertNotNull("photo picker must be launched", started)
            shadowOf(activity).receiveResult(started.intent, Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
        }
        waitForText(str(R.string.chat_send_failed))
        compose.onNodeWithText(str(R.string.chat_send_failed)).assertIsDisplayed()
        assertTrue("failed photo send must keep chat empty", repository.messages.value.isEmpty())
    }

    @Test
    fun `message list renders today yesterday older dates and system message`() {
        val now = System.currentTimeMillis()
        val oldMillis = Calendar.getInstance().apply {
            set(2020, Calendar.JANUARY, 15, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val yesterdayMillis = now - 24L * 60 * 60 * 1000
        val store = PagedStore().apply {
            rooms[ROOM] = mutableListOf(
                message("old", "Позавчера", sentAtMillis = oldMillis),
                message("yesterday", "Вчерашнее", sentAtMillis = yesterdayMillis),
                message("today", "Сегодняшнее", sentAtMillis = now),
                message("sys", "Системное событие", isSystem = true, sentAtMillis = now + 1),
            )
        }
        repository = createRepository(store)
        render()
        compose.waitForIdle()
        compose.onNodeWithText("Системное событие").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.chat_date_today)).assertCountEquals(1)
        compose.onNodeWithText("Позавчера").assertIsDisplayed()
        compose.onNodeWithText("Вчерашнее").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.chat_date_yesterday)).assertIsDisplayed()
        val oldLabel = SimpleDateFormat("d MMMM yyyy", Locale("ru")).format(Date(oldMillis))
        compose.onNodeWithText(oldLabel).assertIsDisplayed()
    }

    private fun writeTestJpeg(name: String): File {
        val file = File(context.cacheDir, name)
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            file.outputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, output))
            }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private class ScriptedTransport : RoomTransport {
        private val events = MutableSharedFlow<RoomIncomingEvent>(extraBufferCapacity = 128)
        override val incomingEvents: Flow<RoomIncomingEvent> = events.asSharedFlow()
        override val incoming: Flow<Message> = incomingEvents.map { it.message }
        var failSend = false

        override suspend fun send(message: Message) {
            if (failSend) error("transport disabled")
        }

        suspend fun deliver(message: Message) {
            events.emit(RoomIncomingEvent(null, message))
        }
    }

    private class PagedStore : PagedMessageStore {
        val rooms = mutableMapOf<String, MutableList<ChatMessage>>()
        var openOutcome: HistoryLoad? = null
        var loadOlderOutcome: HistoryLoad? = null
        var failWrites = false

        override fun load(roomId: String): List<ChatMessage> = rooms[roomId].orEmpty()

        override fun save(roomId: String, messages: List<ChatMessage>): Boolean {
            if (failWrites) return false
            rooms[roomId] = messages.toMutableList()
            return true
        }

        override fun clear(): Boolean = true

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            openOutcome?.let { return it }
            val all = rooms[roomId].orEmpty()
            if (all.isEmpty()) return HistoryLoad.Empty
            val page = all.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = page.firstOrNull()?.sentAtMillis,
                hasOlder = all.size > page.size,
                totalCount = all.size,
            )
        }

        override fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
            loadOlderOutcome?.let { return it }
            val all = rooms[roomId].orEmpty()
            val older = all.filter { it.sentAtMillis < beforeCursor }
            if (older.isEmpty()) return HistoryLoad.Empty
            val page = older.takeLast(limit)
            return HistoryLoad.Loaded(
                messages = page,
                oldestCursor = page.firstOrNull()?.sentAtMillis,
                hasOlder = older.size > page.size,
                totalCount = all.size,
            )
        }

        override fun findById(roomId: String, id: String): ChatMessage? = rooms[roomId]?.firstOrNull { it.id == id }

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            if (failWrites) return false
            val list = rooms.getOrPut(roomId) { mutableListOf() }
            messages.forEach { message ->
                val index = list.indexOfFirst { it.id == message.id }
                if (index >= 0) list[index] = message else list.add(message)
            }
            return true
        }

        override fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
            if (failWrites) return false
            rooms[roomId]?.removeAll { it.id in ids }
            return true
        }

        override fun markAllRead(roomId: String): Boolean {
            if (failWrites) return false
            rooms[roomId]?.replaceAll {
                if (!it.isMine && !it.isSystem) it.copy(status = MessageStatus.Read) else it
            }
            return true
        }

        override fun findRetryableMine(
            roomId: String,
            sinceMillis: Long,
            recipientKey: String?,
        ): List<ChatMessage> = rooms[roomId].orEmpty().filter {
            it.isMine &&
                it.status in setOf(
                    MessageStatus.Failed,
                    MessageStatus.Sending,
                    MessageStatus.Sent,
                    MessageStatus.Delivered,
                )
        }
    }

    private companion object {
        const val ROOM = "ui-room"
    }
}
