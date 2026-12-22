package dev.trainchat.data

import android.content.ContextWrapper
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.RoomTransport
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.Message
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

/** Diagnostic measurements for steady-state single-record work and retained page data (R8-06). */
@RunWith(AndroidJUnit4::class)
class HistoryDiagnosticsMeasurementTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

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
    fun profilesRetainedPageDataAfterOlderLoads() = runBlocking {
        val directory = File(instrumentation.targetContext.cacheDir, "l01-diagnostics-retained")
        directory.deleteRecursively()
        directory.mkdirs()
        val fixtureRoot = File(directory, "files").apply { mkdirs() }
        val context = wrapper(fixtureRoot)
        val roomId = "retained-pages"
        val messageCount = 1_000
        val writer = EncryptedMessageStore(context)
        var index = 0
        while (index < messageCount) {
            val end = minOf(index + 50, messageCount)
            check(writer.upsertMessages(roomId, (index until end).map { messageFor(it) }))
            index = end
        }
        val transport = object : RoomTransport {
            override val incoming: Flow<Message> = emptyFlow()
            override suspend fun send(message: Message) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val repository = ChatRepository(
            transport = transport,
            scope = scope,
            store = EncryptedMessageStore(context),
            isConnected = { true },
            storageDispatcher = Dispatchers.IO,
            localId = "local",
            localName = "Local",
        )
        val result = JSONObject()
        try {
            repository.start()
            repository.switchRoom(roomId)
            withTimeout(15_000) {
                while (repository.totalCount.value < messageCount) delay(20)
            }
            val pssBeforeLoads = Debug.getPss()
            var pages = 0
            while (repository.hasOlder.value && pages < 100) {
                check(repository.loadOlder()) { "older page load failed" }
                pages++
            }
            val loaded = repository.messages.value
            val pssAfterLoads = Debug.getPss()
            result.put("message_count", messageCount)
            result.put("pages_loaded", pages)
            result.put("retained_messages", loaded.size)
            result.put("retained_text_chars", loaded.sumOf { it.text.length })
            result.put("pss_before_loads_kib", pssBeforeLoads)
            result.put("pss_after_loads_kib", pssAfterLoads)
            repository.switchRoom("other-room")
            withTimeout(10_000) {
                while (repository.historyRoom.value != "other-room") delay(20)
            }
            result.put("retained_after_room_switch", repository.messages.value.size)
            result.put("pss_after_room_switch_kib", Debug.getPss())
        } finally {
            repository.close()
            scope.cancel()
            directory.deleteRecursively()
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("trainchat_l01_retained", result.toString()) })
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
