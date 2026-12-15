package dev.trainchat.data

import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.HistoryIssue
import dev.trainchat.chat.MessageStatus
import dev.trainchat.chat.MessageStore
import dev.trainchat.chat.RoomTransport
import dev.trainchat.proto.Message
import dev.trainchat.test.installMainDispatcher
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Только для JVM-тестов. Вместо Android Keystore используется обратимое преобразование. */
@OptIn(ExperimentalCoroutinesApi::class)
class HistoryRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val file get() = File(folder.root, "history.enc")
    private val cipher = object : HistoryFileCipher {
        override fun encrypt(plain: ByteArray) = plain.reversedArray()
        override fun decrypt(bytes: ByteArray) = bytes.reversedArray()
        override fun resetKey() = Unit
    }
    private fun open(
        writer: AtomicFileWriter = AtomicFileWriter(),
        fileCipher: HistoryFileCipher = cipher,
    ) = EncryptedMessageStore(file = file, cipher = fileCipher, writer = writer)

    private val transport = object : RoomTransport {
        override val incoming = emptyFlow<Message>()
        override suspend fun send(message: Message) = Unit
    }

    private fun sample(id: String) = ChatMessage(
        id = id,
        text = id,
        sentAtMillis = 1000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )

    @Test fun normalReopen() {
        open().save("A", listOf(sample("one")))
        assertEquals(listOf("one"), open().load("A").map { it.id })
        assertTrue(open().load("B").isEmpty())
    }

    @Test fun recoverWhenOnlyTempRemains() {
        open().save("A", listOf(sample("one")))
        val tmp = File(folder.root, "history.enc.tmp")
        check(file.renameTo(tmp))
        repeat(2) {
            assertEquals(listOf("one"), open().load("A").map { it.id })
            assertTrue(open().load("B").isEmpty())
        }
    }

    @Test fun failedRenameThenFailedWriteKeepsACopy() {
        open().save("A", listOf(sample("old")))
        open(AtomicFileWriter(rename = { _, _ -> false })).save("A", listOf(sample("new")))
        open(AtomicFileWriter(write = { _, _ -> throw IOException("test") }))
            .save("A", listOf(sample("next")))
        assertEquals(listOf("old"), open().load("A").map { it.id })
    }

    @Test fun switchAfterWriteErrorKeepsLastMessageRecoverable() = checkFailedSwitch(failEncryption = false)

    @Test fun switchAfterEncryptionErrorKeepsLastMessageRecoverable() = checkFailedSwitch(failEncryption = true)

    private fun checkFailedSwitch(failEncryption: Boolean) = runTest {
        val dispatcher = installMainDispatcher()
        try {
            open().save("A", listOf(sample("seed")))
            val attempted = AtomicBoolean()
            val shouldFail = AtomicBoolean(true)
            val store = open(
                AtomicFileWriter(write = { target, bytes ->
                    if (!failEncryption && shouldFail.get()) {
                        attempted.set(true)
                        throw IOException("test write error")
                    }
                    target.writeBytes(bytes)
                }),
                object : HistoryFileCipher by cipher {
                    override fun encrypt(plain: ByteArray): ByteArray {
                        if (failEncryption && shouldFail.get()) {
                            attempted.set(true)
                            throw IOException("test encryption error")
                        }
                        return cipher.encrypt(plain)
                    }
                },
            )
            val chat = ChatRepository(
                transport,
                backgroundScope,
                store = store,
                storageDispatcher = dispatcher,
            )
            chat.start()
            chat.switchRoom("A")
            chat.activateRoom()
            runCurrent()
            assertEquals(listOf("seed"), chat.messages.value.map { it.id })
            val id = checkNotNull(chat.send("last")).id
            chat.switchRoom("B")
            assertTrue(attempted.get())
            assertEquals(HistoryIssue.Switch, chat.historyIssue.value)
            assertEquals("A", chat.historyRoom.value)
            assertFalse(chat.isChatReady())
            assertNull(chat.send("not for B"))
            shouldFail.set(false)
            chat.switchRoom("B")
            assertEquals("B", chat.historyRoom.value)
            assertTrue(chat.messages.value.isEmpty())
            assertTrue(open().load("B").isEmpty())
            assertEquals(listOf("seed", id), open().load("A").map { it.id })
            chat.switchRoom("A")
            chat.activateRoom()
            runCurrent()
            assertTrue("Lost last message after A-B-A", chat.messages.value.any { it.id == id })
            chat.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    // Реальное время: блокирующий writer — тестовый шов, чтобы отменить
    // смену комнаты ровно во время записи.
    @Test fun cancelSwitchDuringWriteAllowsNextMessageToPersist() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        withChat(blockFirstWrite(started, release), release) { chat ->
            val first = checkNotNull(chat.send("first")).id
            val switching = launch { chat.switchRoom("B") }
            withTimeout(5_000) { started.await() }
            switching.cancel()
            release.countDown()
            switching.join()
            assertEquals("A", chat.historyRoom.value)
            val next = checkNotNull(chat.send("after cancellation")).id
            chat.flushNow()
            assertEquals(listOf("seed", first, next), open().load("A").map { it.id })
            assertTrue(open().load("B").isEmpty())
        }
    }

    @Test fun messageDuringSaveSurvivesTwoQueuedRoomSwitches() = checkQueuedSwitches(2_001L, listOf("z", "a"), listOf("seed", "z", "a"))

    @Test
    fun equalTimestampsDuringSaveKeepArrivalOrderAfterReopening() = checkQueuedSwitches(2_000L, listOf("z", "a"), listOf("seed", "z", "a"))

    @Test fun equalTimestampsDuringSaveKeepAscendingIds() = checkQueuedSwitches(2_000L, listOf("a", "z"), listOf("seed", "a", "z"))

    private fun checkQueuedSwitches(secondTime: Long, ids: List<String>, expected: List<String>) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val times = listOf(2_000L, secondTime).iterator()
        withChat(blockFirstWrite(started, release), release, times::next, ids.iterator()::next) { chat ->
            checkNotNull(chat.send("first"))
            val toB = launch { chat.switchRoom("B") }
            withTimeout(5_000) { started.await() }
            checkNotNull(chat.send("during save"))
            assertEquals(expected, chat.messages.value.map { it.id })
            val toC = launch(start = CoroutineStart.UNDISPATCHED) { chat.switchRoom("C") }
            release.countDown()
            toB.join()
            toC.join()
            assertEquals("C", chat.historyRoom.value)
            assertTrue(chat.messages.value.isEmpty())
            assertEquals(expected, open().load("A").map { it.id })
            assertTrue(open().load("B").isEmpty())
            assertTrue(open().load("C").isEmpty())

            chat.switchRoom("A")
            val restored = withTimeout(5_000) { chat.messages.first { it.isNotEmpty() } }
            assertEquals(expected, restored.map { it.id })
        }
    }

    @Test fun cancellingSwitchWhileClearOvertakesWriteAllowsLaterFlush() = runBlocking {
        val writing = CompletableDeferred<Unit>()
        val clearing = CompletableDeferred<Unit>()
        val releaseWrite = CountDownLatch(1)
        val releaseClear = CountDownLatch(1)
        val blocked = AtomicBoolean()
        val writer = AtomicFileWriter(
            write = { target, bytes ->
                if (blocked.compareAndSet(false, true)) {
                    writing.complete(Unit)
                    check(releaseWrite.await(10, TimeUnit.SECONDS))
                }
                target.writeBytes(bytes)
            },
            delete = { target ->
                if (target == file) {
                    clearing.complete(Unit)
                    check(releaseClear.await(10, TimeUnit.SECONDS))
                }
                target.delete()
            },
        )
        try {
            withChat(writer, releaseWrite) { chat ->
                val switching = launch { chat.switchRoom("B") }
                try {
                    withTimeout(5_000) { writing.await() }
                    chat.clear()
                    releaseWrite.countDown()
                    withTimeout(5_000) { clearing.await() }
                    assertTrue(switching.isActive)
                    switching.cancelAndJoin()
                } finally {
                    releaseClear.countDown()
                    releaseWrite.countDown()
                }
                assertEquals("A", chat.historyRoom.value)
                val id = checkNotNull(chat.send("after clear")).id
                chat.flushNow()
                assertEquals(listOf(id), open().load("A").map { it.id })
                assertTrue(open().load("B").isEmpty())
            }
        } finally {
            releaseClear.countDown()
        }
    }

    private fun blockFirstWrite(started: CompletableDeferred<Unit>, release: CountDownLatch): AtomicFileWriter {
        val blocked = AtomicBoolean()
        return AtomicFileWriter(write = { target, bytes ->
            if (blocked.compareAndSet(false, true)) {
                started.complete(Unit)
                check(release.await(10, TimeUnit.SECONDS))
            }
            target.writeBytes(bytes)
        })
    }

    private suspend fun withChat(
        writer: AtomicFileWriter,
        release: CountDownLatch,
        clock: () -> Long = generateSequence(2_000L) { it + 1 }.iterator()::next,
        newId: () -> String = { java.util.UUID.randomUUID().toString() },
        exercise: suspend CoroutineScope.(ChatRepository) -> Unit,
    ) {
        Dispatchers.setMain(Dispatchers.Default)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            assertTrue(open().save("A", listOf(sample("seed"))))
            val chat = ChatRepository(
                transport,
                scope,
                clock = clock,
                newId = newId,
                store = open(writer),
                isConnected = { true },
                persistDebounceMs = 60_000,
            )
            chat.start()
            chat.switchRoom("A")
            withTimeout(5_000) { chat.messages.first { messages -> messages.any { it.id == "seed" } } }
            kotlinx.coroutines.coroutineScope { exercise(chat) }
        } finally {
            release.countDown()
            scope.coroutineContext.job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }

    @Test fun flushAfterClear() = checkFlush(false)

    @Test fun flushAfterCancelledSwitch() = checkFlush(true)

    // Реальное время: clear() ждёт блокирующий store — тестовый шов.
    private fun checkFlush(cancelSwitch: Boolean) = runBlocking {
        Dispatchers.setMain(Dispatchers.Default)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        try {
            val real = open()
            val store = object : MessageStore by real {
                override fun clear(): Boolean {
                    started.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                    return real.clear()
                }
            }
            val chat = ChatRepository(transport, scope, store = store, isConnected = { true })
            chat.start()
            chat.switchRoom("A")
            chat.clear()
            withTimeout(5000) { started.await() }
            if (cancelSwitch) {
                val changing = launch(start = CoroutineStart.UNDISPATCHED) { chat.switchRoom("B") }
                check(changing.isActive)
                changing.cancelAndJoin()
            }
            release.countDown()
            val id = checkNotNull(chat.send("after clear")).id
            chat.flushNow()
            assertTrue("Message not persisted after clear", open().load("A").any { it.id == id })
        } finally {
            release.countDown()
            scope.coroutineContext.job.cancelAndJoin()
            Dispatchers.resetMain()
        }
    }
}
