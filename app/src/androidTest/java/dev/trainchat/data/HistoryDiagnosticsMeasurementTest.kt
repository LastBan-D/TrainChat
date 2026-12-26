package dev.trainchat.data

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Base64
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.R
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.ui.screens.ChatDock
import dev.trainchat.ui.screens.ChatDockState
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.state.ChatStateStore
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Diagnostic measurements for steady-state single-record work and retained page data (R8-06). */
@RunWith(AndroidJUnit4::class)
class HistoryDiagnosticsMeasurementTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun measuresSingleRecordAndRoomCycleDiagnostics() {
        val directory = File(instrumentation.targetContext.cacheDir, "l01-diagnostics-single")
        directory.deleteRecursively()
        directory.mkdirs()
        val report = JSONArray()
        try {
            for (count in listOf(1_000, 5_000)) {
                report.put(measureSingleRecord(directory, count))
            }
        } finally {
            directory.deleteRecursively()
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("trainchat_l01_diagnostics", report.toString()) })
    }

    @Test
    fun profilesRetainedPageDataAfterOlderLoads() {
        // createComposeRule() (v2) owns the test thread's coroutine dispatcher.
        // Blocking it with runBlocking deadlocks Compose idle/virtual-time waits.
        val directory = File(instrumentation.targetContext.cacheDir, "l01-diagnostics-retained")
        directory.deleteRecursively()
        directory.mkdirs()
        val fixtureRoot = File(directory, "files").apply { mkdirs() }
        val context = wrapper(fixtureRoot)
        val roomId = "retained-pages"
        val messageCount = 5_000
        val writer = EncryptedMessageStore(context)
        var index = 0
        while (index < messageCount) {
            val end = minOf(index + 50, messageCount)
            check(
                writer.upsertMessages(
                    roomId,
                    (index until end).map { messageFor(it).copy(imageBase64 = if (it % 10 == 0) diagnosticPhoto(it) else null) },
                ),
            )
            index = end
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val transport = SwitchableTransport(scope)
        val repository = ChatRepository(
            transport = transport,
            scope = scope,
            store = EncryptedMessageStore(context),
            isConnected = { true },
            storageDispatcher = Dispatchers.IO,
            localId = "local",
            localName = "Local",
        )
        val connection = ConnectionManager(context, scope, "Diagnostic fixture", transport)
        val screenState = ChatStateStore(repository, connection, transport)
        val showDock = mutableStateOf(false)
        val result = JSONArray()
        try {
            repository.start()
            scope.launch { repository.switchRoom(roomId) }
            compose.waitUntil(timeoutMillis = 15_000) { repository.historyRoom.value == roomId }
            compose.setContent {
                MaterialTheme {
                    if (showDock.value) {
                        val messages by repository.messages.collectAsState()
                        ChatDock(messages, 0, ChatDockState.Full, true, {}, {}, repository)
                    } else {
                        ChatScreen(onBack = {}, state = screenState)
                    }
                }
            }
            for (surface in listOf("chat", "player_chat_dock")) {
                compose.runOnIdle { showDock.value = surface == "player_chat_dock" }
                compose.waitUntil(timeoutMillis = 10_000) {
                    compose.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty()
                }
                scope.launch { repository.switchRoom(roomId) }
                compose.waitUntil(timeoutMillis = 15_000) {
                    repository.historyRoom.value == roomId && repository.totalCount.value >= messageCount
                }
                result.put(loadPagesFromChat(surface, messageCount, repository))
                scope.launch { repository.switchRoom("other-room") }
                compose.waitUntil(timeoutMillis = 10_000) { repository.historyRoom.value == "other-room" }
                check(repository.messages.value.isEmpty()) { "old page data survived room switch" }
            }
        } finally {
            repository.close()
            scope.cancel()
            directory.deleteRecursively()
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("trainchat_l01_retained", result.toString()) })
    }

    private fun loadPagesFromChat(surface: String, messageCount: Int, repository: ChatRepository): JSONObject {
        val loadOlderText = instrumentation.targetContext.getString(R.string.chat_load_older)
        val samples = JSONArray()
        val initialPss = Debug.getPss()
        // A real drag away from the bottom clears followBottom, as for a user
        // reading older history. Programmatic scroll alone leaves autoscroll
        // active, so older-page loads fight the animateScrollToItem effect.
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        var pages = 0
        val visited = mutableSetOf<String>()
        while (true) {
            val window = repository.messages.value
            check(window.size in 1..ChatRepository.HISTORY_WINDOW_SIZE)
            val first = window.first().id.removePrefix("diag-").toInt()
            window.forEachIndexed { index, message ->
                check(message.id == "diag-${first + index}") { "$surface: gap after $first at $index" }
                visited.add(message.id)
            }
            if (!repository.hasOlder.value) break
            val manual = surface == "player_chat_dock" || repository.hasNewer.value
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            // Once the window slides, Chat also uses the explicit older button.
            if (manual) {
                compose.onNodeWithText(loadOlderText).performClick()
            }
            compose.waitUntil(timeoutMillis = 10_000) {
                !repository.loadingOlder.value && repository.messages.value.firstOrNull()?.id != window.first().id
            }
            check(repository.messages.value.first().id.removePrefix("diag-").toInt() < first)
            pages++
            samples.put(Debug.getPss())
        }
        val loaded = repository.messages.value
        check(loaded.first().id == "diag-0" && visited.size == messageCount && "diag-${messageCount - 1}" in visited)
        return JSONObject()
            .put("surface", surface)
            .put("pages_loaded", pages)
            .put("visited_messages", visited.size)
            .put("retained_messages", loaded.size)
            .put("retained_text_chars", loaded.sumOf { it.text.length })
            .put("retained_photo_base64_bytes", loaded.sumOf { it.imageBase64?.length ?: 0 })
            .put("pss_before_loads_kib", initialPss)
            .put("pss_samples_kib", samples)
    }

    private fun diagnosticPhoto(index: Int): String {
        val side = 192
        val random = Random(index)
        val pixels = IntArray(side * side) { random.nextInt() or 0xff000000.toInt() }
        val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output))
        } finally {
            bitmap.recycle()
        }
        return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    private fun measureSingleRecord(directory: File, count: Int): JSONObject {
        val fixtureRoot = File(directory, "$count-files").apply { mkdirs() }
        val context = wrapper(fixtureRoot)
        val roomA = "diagnostic-a-$count"
        val roomB = "diagnostic-b-$count"
        val writer = EncryptedMessageStore(context)
        for (room in listOf(roomA, roomB)) {
            var index = 0
            while (index < count) {
                val end = minOf(index + 50, count)
                check(writer.upsertMessages(room, (index until end).map { messageFor(it) }))
                index = end
            }
        }
        val result = JSONObject().put("message_count", count)
        val coldAppend = EncryptedMessageStore(context)
        result.put("cold_append", measure { check(coldAppend.upsertMessages(roomA, listOf(messageFor(count)))) })
        result.put("warm_append", measure { check(coldAppend.upsertMessages(roomA, listOf(messageFor(count + 1)))) })
        result.put(
            "warm_update",
            measure {
                check(coldAppend.upsertMessages(roomA, listOf(messageFor(5).copy(text = "updated record"))))
            },
        )
        val coldUpdate = EncryptedMessageStore(context)
        result.put(
            "cold_update",
            measure {
                check(coldUpdate.upsertMessages(roomA, listOf(messageFor(6).copy(text = "cold update"))))
            },
        )
        val cycle = EncryptedMessageStore(context)
        result.put("cycle_open_a", measure { check(cycle.openRoom(roomA, 50) is dev.trainchat.chat.HistoryLoad.Loaded) })
        result.put("cycle_open_b", measure { check(cycle.openRoom(roomB, 50) is dev.trainchat.chat.HistoryLoad.Loaded) })
        result.put("cycle_open_a_again", measure { check(cycle.openRoom(roomA, 50) is dev.trainchat.chat.HistoryLoad.Loaded) })
        result.put("cycle_append_a", measure { check(cycle.upsertMessages(roomA, listOf(messageFor(count + 2)))) })
        fixtureRoot.deleteRecursively()
        return result
    }

    private fun measure(block: () -> Unit): JSONObject {
        RoomStoreDiagnostics.reset()
        val before = RoomStoreDiagnostics.snapshot()
        val started = SystemClock.elapsedRealtimeNanos()
        block()
        val elapsedMs = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0
        val resources = JSONObject()
        RoomStoreDiagnostics.delta(before).forEach { (key, value) -> resources.put(key, value) }
        return JSONObject()
            .put("elapsed_ms", elapsedMs)
            .put("resources", resources)
    }

    private fun wrapper(fixtureRoot: File): ContextWrapper = object : ContextWrapper(instrumentation.targetContext) {
        override fun getFilesDir(): File = fixtureRoot
    }

    private fun messageFor(index: Int): ChatMessage = ChatMessage(
        id = "diag-$index",
        text = "Synthetic diagnostic message $index ".repeat(5),
        sentAtMillis = 1_700_000_000_000L + index,
        isMine = index % 2 == 0,
        status = MessageStatus.Read,
        imageBase64 = if (index % 10 == 0) "QUJD" + "A".repeat(2_000) else null,
    )
}
