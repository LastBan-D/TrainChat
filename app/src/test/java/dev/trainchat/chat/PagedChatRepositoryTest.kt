package dev.trainchat.chat

import dev.trainchat.data.AtomicFileWriter
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.HistoryFileCipher
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatDelete
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatImageChunk
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.proto.Reaction
import dev.trainchat.proto.Typing
import dev.trainchat.test.installMainDispatcher
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass")
class PagedChatRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `history window stays bounded while paging in both directions and receiving messages`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = EncryptedMessageStore(
                file = File(folder.root, "history.enc"),
                cipher = TestCipher(),
                roomDirectory = File(folder.root, "chat-history"),
            )
            val seeded = List(260) { index ->
                val message = seedMessage("m$index")
                if (index == 5) message.copy(imageBase64 = "YWJjZA==") else message
            }
            assertTrue(store.save("room-a", seeded))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            repeat(2) { assertTrue(repository.loadOlder()) }
            assertEquals(seeded.subList(110, 260), repository.messages.value)
            transport.deliver(ChatMessageWire(id = "incoming", text = "first", sentAtMillis = 2_000L, senderId = "peer"))
            runCurrent()
            assertEquals(150, repository.messages.value.size)
            assertEquals("m111", repository.messages.value.first().id)
            assertTrue(repository.loadOlder())
            assertEquals(seeded.subList(61, 211), repository.messages.value)
            assertTrue(repository.hasNewer.value)

            transport.deliver(ChatMessageWire(id = "background", text = "second", sentAtMillis = 3_000L, senderId = "peer"))
            runCurrent()
            assertEquals(seeded.subList(61, 211), repository.messages.value)
            assertEquals("background", repository.notificationMessages.value.last().id)
            assertTrue(repository.loadOlder())
            assertTrue(repository.loadOlder())
            assertEquals(seeded.take(150), repository.messages.value)
            assertFalse(repository.hasOlder.value)
            assertTrue(repository.loadNewer())
            assertEquals(seeded.subList(50, 200), repository.messages.value)
            assertTrue(repository.openRecentHistory())
            assertEquals("background", repository.messages.value.last().id)
            assertFalse(repository.hasNewer.value)
            assertEquals(262, store.load("room-a").size)
            assertEquals("YWJjZA==", store.findById("room-a", "m5")?.imageBase64)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending history remains navigable when the base snapshot cannot be read`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val durable = EncryptedMessageStore(
                file = File(folder.root, "history.enc"),
                cipher = TestCipher(),
                roomDirectory = File(folder.root, "chat-history"),
            )
            val pending = List(220) { index -> seedMessage("m$index") }
            assertTrue(durable.savePendingChanges("room-a", PendingChanges(messages = pending)))
            val unavailable = object : PagedMessageStore by durable {
                override fun openRoom(roomId: String, limit: Int): HistoryLoad = HistoryLoad.Error
            }
            val repository = ChatRepository(
                TestTransport(),
                scope = backgroundScope,
                store = unavailable,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            assertEquals(pending.takeLast(150), repository.messages.value)
            assertTrue(repository.loadOlder())
            assertEquals(pending.subList(20, 170), repository.messages.value)
            assertEquals(220, repository.totalCount.value)
            assertTrue(repository.loadOlder())
            assertEquals(pending.take(150), repository.messages.value)
            assertFalse(repository.hasOlder.value)
            assertTrue(repository.loadNewer())
            assertEquals(pending.subList(50, 200), repository.messages.value)
            assertTrue(repository.loadNewer())
            assertEquals(pending.takeLast(150), repository.messages.value)
            assertFalse(repository.hasNewer.value)
            assertEquals(pending, durable.loadPendingChanges("room-a")?.messages)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `repository opens a bounded page loads older records and persists mutations`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 120).map { index ->
                ChatMessage(
                    id = "m$index",
                    text = "seed $index",
                    sentAtMillis = 1_000L,
                    isMine = index == 10,
                    status = if (index == 10) MessageStatus.Read else MessageStatus.Delivered,
                    senderId = if (index == 10) "me" else "peer",
                    senderName = if (index == 10) "Me" else "Peer",
                )
            }
            assertTrue(store.save("room-a", seeded))
            val transport = TestTransport()
            var nextId = 0
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "new-${nextId++}" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            assertEquals(50, repository.messages.value.size)
            assertEquals((70 until 120).map { "m$it" }, repository.messages.value.map { it.id })
            assertEquals(120, repository.totalCount.value)
            assertTrue(repository.hasOlder.value)
            assertEquals(119, repository.unread.value)

            assertTrue(repository.loadOlder())
            assertEquals(100, repository.messages.value.size)
            assertEquals("m20", repository.messages.value.first().id)
            assertTrue(repository.loadOlder())
            assertEquals(120, repository.messages.value.size)
            assertEquals("m0", repository.messages.value.first().id)
            assertFalse(repository.hasOlder.value)
            assertFalse(repository.loadOlder())

            assertTrue(repository.edit("m10", "edited older record"))
            assertTrue(transport.sent.any { it is ChatEdit && it.id == "m10" })
            assertTrue(repository.react("m3", "👍"))
            val sent = repository.send("hello bounded")
            assertNotNull(sent)
            assertEquals(MessageStatus.Sent, sent?.status)
            assertTrue(repository.delete("m5"))

            transport.deliver(ChatMessageWire(id = "incoming", text = "from peer", sentAtMillis = 5_000L, senderId = "peer"))
            runCurrent()
            assertEquals("incoming", repository.messages.value.last().id)
            assertTrue(transport.sent.any { it is ChatAck && it.id == "incoming" })
            // 119 исходных минус удалённая непрочитанная m5 плюс входящая = 119.
            assertEquals(119, repository.unread.value)

            repository.markRead()
            runCurrent()
            assertEquals(0, repository.unread.value)

            val reopened = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            val total = (reopened.openRoom("room-a", 10) as HistoryLoad.Loaded).totalCount
            assertEquals(121, total)
            assertEquals("edited older record", reopened.findById("room-a", "m10")?.text)
            assertEquals(mapOf("👍" to 1), reopened.findById("room-a", "m3")?.reactions)
            assertNull(reopened.findById("room-a", "m5"))
            assertEquals("hello bounded", reopened.findById("room-a", "new-0")?.text)
            assertEquals(MessageStatus.Sent, reopened.findById("room-a", "new-0")?.status)
            assertEquals(MessageStatus.Read, reopened.findById("room-a", "incoming")?.status)
            assertEquals(0, (reopened.openRoom("room-a", 10) as HistoryLoad.Loaded).unreadCount)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `concurrent reactions preserve both record updates`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            val original = ChatMessage(
                id = "own",
                text = "message",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Sent,
            )
            assertTrue(store.save("room-a", listOf(original)))
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            val first = async { repository.react("own", "👍") }
            val second = async { repository.react("own", "🔥") }
            runCurrent()

            assertTrue(first.await())
            assertTrue(second.await())
            val expected = mapOf("👍" to 1, "🔥" to 1)
            assertEquals(expected, repository.messages.value.single().reactions)
            assertEquals(expected, store.findById("room-a", "own")?.reactions)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `image header is not acknowledged until assembled image is committed`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                imageValidator = { true },
                imageDispatcher = dispatcher,
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            val header = ChatMessageWire(
                id = "photo",
                text = "caption",
                sentAtMillis = 1_000L,
                imageChunks = 1,
                senderId = "peer",
                senderKey = "peer-key",
            )
            transport.deliver(header)
            runCurrent()
            assertTrue(transport.sent.none { it is ChatAck && it.id == "photo" })

            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            transport.deliver(
                dev.trainchat.proto.ChatImageChunk(
                    messageId = "photo",
                    index = 0,
                    total = 1,
                    data = "AQID",
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            runCurrent()
            assertTrue(transport.sent.none { it is ChatAck && it.id == "photo" })
            assertNull(store.findById("room-a", "photo")?.imageBase64)

            cipher.failOnEncryptNumber = null
            transport.deliver(header)
            runCurrent()
            transport.deliver(
                dev.trainchat.proto.ChatImageChunk(
                    messageId = "photo",
                    index = 0,
                    total = 1,
                    data = "AQID",
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            runCurrent()
            assertEquals("AQID", store.findById("room-a", "photo")?.imageBase64)
            assertTrue(transport.sent.any { it is ChatAck && it.id == "photo" })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `interrupted sending message is retried after reconnect`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            val interrupted = ChatMessage(
                id = "interrupted",
                text = "send before process death",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Sending,
            )
            assertTrue(store.save("room-a", listOf(interrupted)))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            repository.retryFailed(sinceMillis = 0L)
            runCurrent()

            assertEquals(MessageStatus.Sent, store.findById("room-a", "interrupted")?.status)
            assertTrue(transport.sent.any { it is ChatMessageWire && it.id == "interrupted" })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `paged commit failures reject outgoing and incoming without ack or visible append`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(store.save("room-a", listOf(seedMessage("m0"))))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "out-failed" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(listOf("m0"), repository.messages.value.map { it.id })

            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            assertNull(repository.send("not durable"))
            assertTrue(repository.messages.value.none { it.id == "out-failed" })
            assertTrue(transport.sent.none { it is ChatMessageWire && it.id == "out-failed" })

            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            transport.deliver(ChatMessageWire(id = "in-failed", text = "retry later", sentAtMillis = 5_000L, senderId = "peer"))
            runCurrent()
            assertTrue(repository.messages.value.none { it.id == "in-failed" })
            assertTrue(transport.sent.none { it is ChatAck && it.id == "in-failed" })
            cipher.failOnEncryptNumber = null
            assertEquals(1, (store.openRoom("room-a", 10) as HistoryLoad.Loaded).totalCount)
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `paged pending merge failure stays retryable through flushNow`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            // Recreate the store as a process restart would: the cached index
            // must not hide a damaged on-disk manifest.
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)

            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "pending-0" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)
            assertNotNull(repository.send("accepted while history was unreadable"))
            assertEquals(listOf("pending-0"), store.loadPending("room-a")?.map { it.id })

            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertEquals("pending-0", repository.messages.value.last().id)
            assertEquals(listOf("pending-0"), store.loadPending("room-a")?.map { it.id })
            assertEquals(60, store.openRoom("room-a", 10).let { (it as HistoryLoad.Loaded).totalCount })

            cipher.failOnEncryptNumber = null
            repository.flushNow()
            assertNull(repository.historyIssue.value)
            assertTrue(store.loadPending("room-a").orEmpty().isEmpty())
            val page = store.openRoom("room-a", 10) as HistoryLoad.Loaded
            assertEquals(61, page.totalCount)
            assertEquals("pending-0", page.messages.last().id)
            // A repeated flush is idempotent and does not duplicate the pending row.
            repository.flushNow()
            assertEquals(61, (store.openRoom("room-a", 10) as HistoryLoad.Loaded).totalCount)

            val fresh = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val all = fresh.load("room-a")
            assertEquals(61, all.size)
            assertEquals("pending-0", all.last().id)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `paged legacy migration failure is retryable without replacing the source`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            var failMoves = true
            val store = EncryptedMessageStore(
                file = legacy,
                cipher = cipher,
                roomDirectory = root,
                rename = { from, to ->
                    if (failMoves && from.name.contains(".staging-")) {
                        // Fail the transactional directory commit; the automatic retry inside
                        // activateRoom then fails at its first chunk encryption instead of
                        // bypassing staging silently.
                        cipher.failOnEncryptNumber = cipher.encryptCalls + 1
                        false
                    } else {
                        AtomicFileWriter.atomicReplace(from, to)
                    }
                },
            )
            val plain = """
                {"roomId":"room-a","messages":[{"id":"legacy-0","text":"old record",
                "sentAtMillis":1000,"isMine":false,"status":"Delivered","senderId":"peer"}],
                "schemaVersion":1}
            """.trimIndent()
            val sourceBytes = cipher.encrypt(plain.toByteArray(Charsets.UTF_8))
            legacy.writeBytes(sourceBytes)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "blocked" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertEquals(listOf("legacy-0"), repository.messages.value.map { it.id })
            assertTrue(legacy.exists())
            assertNull(repository.send("rejected while migration pending"))
            assertTrue(transport.sent.isEmpty())
            // Mutations must fail closed while the legacy source is still authoritative.
            assertFalse(repository.delete("legacy-0"))
            repository.markRead()
            assertTrue(repository.messages.value.any { it.id == "legacy-0" })
            assertTrue(repository.messages.value.none { it.status == MessageStatus.Read })

            failMoves = false
            cipher.failOnEncryptNumber = null
            repository.flushNow()
            assertNull(repository.historyIssue.value)
            assertFalse(legacy.exists())
            assertEquals(listOf("legacy-0"), repository.messages.value.map { it.id })
            repository.flushNow()
            val fresh = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals(listOf("legacy-0"), fresh.load("room-a").map { it.id })
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending mutation for record outside loaded window survives flush`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(senderKey = "peer-key", sentAtMillis = 1_000L + index)
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)
            assertNotNull(repository.send("pending before retry"))

            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertTrue("m0 must be outside the loaded 50-message window", repository.messages.value.none { it.id == "m0" })

            transport.deliver(ChatEdit(id = "m0", text = "edited old", senderId = "peer", senderKey = "peer-key"))
            transport.deliver(Reaction(messageId = "m0", emoji = "👍", senderId = "peer"))
            runCurrent()

            cipher.failOnEncryptNumber = null
            repository.flushNow()
            runCurrent()
            val flushed = store.findById("room-a", "m0")
            assertEquals("edited old", flushed?.text)
            assertEquals(1, flushed?.reactions?.get("👍"))
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `paged send after clear waits for clear and survives`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertTrue(store.save("room-a", listOf(seedMessage("m0"))))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                newId = { "after-clear" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoom()
            runCurrent()
            assertEquals(listOf("m0"), repository.messages.value.map { it.id })

            repository.clear()
            val deferred = async { repository.send("after clear") }
            runCurrent()
            val sent = deferred.await()
            assertNotNull(sent)
            assertEquals(listOf("after-clear"), store.load("room-a").map { it.id })
            assertEquals(listOf("after-clear"), repository.messages.value.map { it.id })
            assertTrue(transport.sent.any { it is ChatMessageWire && it.id == "after-clear" })
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `clear queued behind room switch keeps new room ready`() = runTest {
        installMainDispatcher()
        val ioExecutor = Executors.newFixedThreadPool(2)
        val io = ioExecutor.asCoroutineDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val raw = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(raw.save("room-a", listOf(seedMessage("seed-a"))))
            val gated = GatedPagedStore(raw)
            var expectedRoom = "room-a"
            var nextId = 0
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                newId = { "after-clear-${nextId++}" },
                store = gated,
                isConnected = { true },
                expectedRoom = { expectedRoom },
                storageDispatcher = io,
            )
            repository.start()
            repository.switchRoom("room-a")
            awaitReal { repository.messages.value.map { it.id } == listOf("seed-a") }

            gated.arm.set(true)
            val blockedSend = async { repository.send("accepted before room switch") }
            gated.entered.await()
            expectedRoom = "room-b"
            val switch = async { repository.switchRoom("room-b") }
            runCurrent()
            assertFalse(switch.isCompleted)

            repository.clear()
            val afterClear = async { repository.send("new room remains writable") }
            runCurrent()
            assertFalse(afterClear.isCompleted)
            gated.release.countDown()
            awaitReal { blockedSend.isCompleted && switch.isCompleted && afterClear.isCompleted }
            blockedSend.await()
            assertEquals("room-b", repository.historyRoom.value)
            assertTrue(repository.isChatReady())
            assertNotNull(afterClear.await())
            repository.flushNow()
            repository.close()

            val reopened = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(reopened.load("room-a").isEmpty())
            assertEquals(listOf("after-clear-1"), reopened.load("room-b").map { it.id })
        } finally {
            shutdownAndWait(ioExecutor)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `clear before room switches preserves ordered transitions`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(store.save("room-a", listOf(seedMessage("seed-a"))))
            var expectedRoom = "room-a"
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                newId = { "after-clear" },
                store = store,
                isConnected = { true },
                expectedRoom = { expectedRoom },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            awaitReal { repository.messages.value.map { it.id } == listOf("seed-a") }

            repository.clear()
            expectedRoom = "room-b"
            val toB = async { repository.switchRoom("room-b") }
            awaitReal { toB.isCompleted }
            toB.await()
            assertEquals("room-b", repository.historyRoom.value)
            assertTrue(repository.isChatReady())

            expectedRoom = "room-c"
            repository.switchRoom("room-c")
            assertEquals("room-c", repository.historyRoom.value)
            assertTrue(repository.isChatReady())
            assertNotNull(repository.send("room c remains writable"))
            repository.flushNow()
            repository.close()

            val reopened = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(reopened.load("room-a").isEmpty())
            assertTrue(reopened.load("room-b").isEmpty())
            assertEquals(listOf("after-clear"), reopened.load("room-c").map { it.id })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `cleared and deleted incoming messages stay gone across reconnect and reopen`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertTrue(store.save("room-a", List(260) { index -> seedMessage("m$index") }))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertFalse(repository.messages.value.any { it.id == "m0" })

            val cleared = ChatMessageWire(id = "m0", text = "cleared", sentAtMillis = 2L, senderId = "peer")
            repository.clear()
            transport.deliver(cleared)
            runCurrent()
            assertTrue(repository.messages.value.isEmpty())
            assertEquals(0, repository.unread.value)

            val deleted = cleared.copy(id = "deleted", text = "deleted", senderKey = "peer-key")
            transport.deliver(deleted)
            runCurrent()
            assertEquals(listOf("deleted"), repository.messages.value.map { it.id })
            transport.deliver(ChatDelete(id = deleted.id, senderId = deleted.senderId, senderKey = deleted.senderKey))
            runCurrent()
            assertTrue(repository.messages.value.isEmpty())
            repository.close()

            val reopened = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val reconnectedTransport = TestTransport()
            val reconnected = ChatRepository(
                reconnectedTransport,
                scope = backgroundScope,
                store = reopened,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            reconnected.start()
            reconnected.switchRoom("room-a")
            runCurrent()
            reconnectedTransport.deliver(cleared)
            reconnectedTransport.deliver(deleted)
            reconnectedTransport.deliver(cleared.copy(id = "new"))
            runCurrent()
            assertEquals(listOf("new"), reopened.load("room-a").map { it.id })
            assertEquals(listOf("new"), reconnected.messages.value.map { it.id })
            assertEquals(1, reconnected.unread.value)
            assertEquals(listOf("m0", "deleted", "new"), reconnectedTransport.sent.filterIsInstance<ChatAck>().map { it.id })

            reconnected.switchRoom("room-b")
            runCurrent()
            reconnectedTransport.deliver(cleared)
            runCurrent()
            assertEquals(listOf("m0"), reopened.load("room-b").map { it.id })
            reconnected.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending delete and mark read survive retry and reopen`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)

            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "pending-0" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)
            assertNotNull(repository.send("accepted before retry"))
            assertEquals(listOf("pending-0"), store.loadPendingChanges("room-a")?.messages?.map { it.id })

            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertEquals(60, repository.unread.value)
            assertEquals("pending-0", repository.messages.value.last().id)

            // A failed pending read-mark must leave the badge and rows untouched.
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.markRead()
            assertEquals(60, repository.unread.value)
            assertTrue(repository.messages.value.any { it.status == MessageStatus.Delivered })

            cipher.failOnEncryptNumber = null
            repository.markRead()
            assertEquals(0, repository.unread.value)
            assertTrue(store.loadPendingChanges("room-a")?.markAllRead == true)
            assertTrue(repository.messages.value.none { it.isUnreadForTest() })

            // Deleting an older base row while pending must persist a tombstone.
            assertTrue(repository.delete("m20"))
            assertTrue("m20" in store.loadPendingChanges("room-a")!!.deletedIds)

            repository.flushNow()
            assertNull(repository.historyIssue.value)
            assertTrue(store.loadPendingChanges("room-a")?.messages.orEmpty().isEmpty())
            assertTrue(store.loadPendingChanges("room-a")?.deletedIds.orEmpty().isEmpty())
            assertNull(store.findById("room-a", "m20"))
            assertNotNull(store.findById("room-a", "pending-0"))
            assertEquals(60, store.openRoom("room-a", 10).let { (it as HistoryLoad.Loaded).totalCount })
            assertEquals(MessageStatus.Read, store.findById("room-a", "m0")?.status)
            assertEquals(0, (store.openRoom("room-a", 10) as HistoryLoad.Loaded).unreadCount)
            repository.close()

            val freshStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val fresh = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = freshStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            fresh.start()
            fresh.switchRoom("room-a")
            fresh.activateRoom()
            runCurrent()
            assertNull(fresh.historyIssue.value)
            assertTrue(fresh.messages.value.none { it.id == "m20" })
            assertTrue(fresh.messages.value.any { it.id == "pending-0" })
            assertTrue(fresh.messages.value.none { it.isUnreadForTest() })
            assertEquals(60, fresh.totalCount.value)
            fresh.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending persistence merges stale snapshots and keeps tombstones and mark read`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = PendingCaptureStore()
            val flow = MutableStateFlow<List<ChatMessage>>(emptyList())
            val host = object : HistoryPersistence.Host {
                override fun onRoomSwitched(room: String) {
                    flow.value = emptyList()
                }

                override fun onHistoryLoaded(loaded: List<ChatMessage>): List<ChatMessage> {
                    flow.value = loaded
                    return loaded
                }

                override fun onPagedHistoryLoaded(
                    loaded: List<ChatMessage>,
                    oldestCursor: Long?,
                    hasOlder: Boolean,
                    totalCount: Int,
                    unreadCount: Int,
                ): List<ChatMessage> {
                    flow.value = loaded
                    return loaded
                }

                override fun onLoadError(room: String) = Unit

                override fun onHistoryCleared() {
                    flow.value = emptyList()
                }

                override suspend fun <T> withStateLock(block: suspend () -> T): T = block()
            }
            val persistence = HistoryPersistence(
                store = store,
                scope = backgroundScope,
                messages = flow,
                storageDispatcher = dispatcher,
                isConnected = { true },
                expectedRoom = null,
                persistDebounceMs = 0,
                host = host,
            )
            persistence.switchRoom("room-a")
            persistence.activateRoom()
            runCurrent()
            val generation = persistence.generation
            val a = seedMessage("a")
            val b = seedMessage("b")

            assertTrue(persistence.persistPending("room-a", generation, listOf(a)))
            // A stale snapshot from another in-flight commit must not drop the already saved record.
            assertTrue(persistence.persistPending("room-a", generation, listOf(b)))
            assertEquals(setOf("a", "b"), store.pending.messages.map { it.id }.toSet())

            assertTrue(persistence.persistPending("room-a", generation, listOf(b), deletes = setOf("a")))
            assertEquals(setOf("a"), store.pending.deletedIds)
            assertEquals(listOf("b"), store.pending.messages.map { it.id })

            assertTrue(persistence.persistPending("room-a", generation, listOf(a, b), revivedIds = setOf("a")))
            assertTrue(store.pending.deletedIds.isEmpty())
            assertEquals(setOf("a", "b"), store.pending.messages.map { it.id }.toSet())

            assertTrue(persistence.persistPending("room-a", generation, listOf(a, b), markAllRead = true))
            assertTrue(store.pending.markAllRead)
            assertTrue(persistence.persistPending("room-a", generation, listOf(a)))
            assertTrue("later snapshot keeps mark-all-read", store.pending.markAllRead)
            assertEquals(setOf("a", "b"), store.pending.messages.map { it.id }.toSet())

            // Legacy boolean read overlays keep covering records they already contained
            // and freeze that boundary as explicit ids before newer records merge.
            assertEquals(setOf("a", "b"), store.pending.readIds)
            assertTrue(persistence.persistPending("room-a", generation, listOf(a, b), markReadIds = setOf("a")))
            assertEquals(setOf("a", "b"), store.pending.readIds)
            store.pending = PendingChanges()
            assertTrue(persistence.persistPending("room-a", generation, listOf(a), markAllRead = true, markReadIds = setOf("a")))
            assertEquals(setOf("a"), store.pending.readIds)
            assertTrue(persistence.persistPending("room-a", generation, listOf(a, b)))
            assertEquals(setOf("a"), store.pending.readIds)
            assertEquals(setOf("a", "b"), store.pending.messages.map { it.id }.toSet())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `room switch waits for gated paged mutation without blocking Main`() = runTest {
        val dispatcher = installMainDispatcher()
        val ioExecutor = Executors.newFixedThreadPool(2)
        val io = ioExecutor.asCoroutineDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val raw = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(raw.save("room-a", listOf(seedMessage("seed-a"))))
            val gated = GatedPagedStore(raw)
            val transport = TestTransport()
            var nextId = 0
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "new-${nextId++}" },
                store = gated,
                isConnected = { true },
                storageDispatcher = io,
            )
            repository.start()
            repository.switchRoom("room-a")
            awaitReal { repository.messages.value.map { it.id } == listOf("seed-a") && repository.historyIssue.value == null }

            gated.arm.set(true)
            val mutation = async { repository.send("accepted while switching") }
            gated.entered.await()

            val switch = async { repository.switchRoom("room-b") }
            runCurrent()
            assertFalse(switch.isCompleted)
            val mainProgress = async { "main task ran" }
            runCurrent()
            assertEquals("main task ran", mainProgress.await())

            gated.release.countDown()
            awaitReal { mutation.isCompleted && switch.isCompleted }
            val sent = mutation.await()
            assertNotNull("accepted record should be reported to caller", sent)

            var inB: ChatMessage? = null
            var sendInB: kotlinx.coroutines.Job? = null
            awaitReal {
                if (sendInB?.isCompleted == true && inB == null) sendInB = null
                if (inB == null && sendInB == null) {
                    sendInB = launch {
                        val accepted = repository.send("only room b")
                        if (accepted != null) inB = accepted
                    }
                }
                runCurrent()
                inB != null
            }
            assertEquals(MessageStatus.Sent, inB?.status)
            repository.flushNow()
            repository.close()

            val fresh = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            val roomA = fresh.openRoom("room-a", 100) as HistoryLoad.Loaded
            assertEquals(listOf("seed-a", "new-0"), roomA.messages.map { it.id })
            val roomB = fresh.openRoom("room-b", 100) as HistoryLoad.Loaded
            assertEquals(listOf("new-1"), roomB.messages.map { it.id })
        } finally {
            shutdownAndWait(ioExecutor)
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `incoming message during history activation survives reopen`() = runTest {
        installMainDispatcher()
        val ioExecutor = Executors.newFixedThreadPool(4)
        val storage = ioExecutor.asCoroutineDispatcher()
        val repoScope = CoroutineScope(storage + SupervisorJob())
        try {
            val root = File(folder.root, "chat-history")
            val legacyFile = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val raw = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertTrue(raw.save("room-a", listOf(seedMessage("seed"))))
            val gated = GatedOpenStore(raw).apply { arm.set(true) }
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = repoScope,
                clock = { 5_000L },
                store = gated,
                isConnected = { true },
                storageDispatcher = storage,
            )
            repository.start()
            repository.switchRoom("room-a")
            assertTrue("activation did not reach gated openRoom", gated.entered.await(5, TimeUnit.SECONDS))

            transport.deliver(
                ChatMessageWire(
                    id = "first-1",
                    text = "first after connect",
                    sentAtMillis = 5_000L,
                    senderId = "peer",
                ),
            )
            // Sentinel: коллектор последователен, поэтому peerTyping доказывает,
            // что предыдущее сообщение уже обработано (или потеряно).
            transport.deliver(Typing(active = true, senderId = "peer"))
            gated.release.countDown()

            // The state flow is an explicit completion signal from the ordered event collector.
            withContext(Dispatchers.IO) {
                withTimeout(2_000) { repository.peerTyping.first { it } }
            }

            runCurrent()
            transport.awaitSent(2_000) {
                it is ChatAck && it.id == "first-1" && !it.read
            }
            runCurrent()

            assertTrue(
                "incoming message during activation must reach the window",
                repository.messages.value.any { it.id == "first-1" },
            )
            assertTrue(
                "incoming message during activation must be acknowledged",
                transport.sent.any { it is ChatAck && it.id == "first-1" && !it.read },
            )

            repository.flushNow()
            repository.close()
            val reopened = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
            assertNotNull(reopened.findById("room-a", "first-1"))
        } finally {
            repoScope.cancel()
            shutdownAndWait(ioExecutor)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `older page is discarded after a second revision change`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val (_, _, _, raw) = seededRoom()
            var reads = 0
            lateinit var repository: ChatRepository
            repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = raw,
                isConnected = { true },
                storageDispatcher = dispatcher,
                olderPageGate = {
                    reads++
                    assertTrue(repository.delete("m$reads"))
                },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertFalse(repository.loadOlder())
            assertEquals(2, reads)
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })
            assertTrue(repository.hasOlder.value)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `older page after gated delete is retried without the deleted record`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val (root, legacyFile, cipher, raw) = seededRoom()
            val gate = CompletableDeferred<Unit>()
            val armed = AtomicBoolean(true)
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = raw,
                isConnected = { true },
                storageDispatcher = dispatcher,
                olderPageGate = { if (armed.compareAndSet(true, false)) gate.await() },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })

            val loading = async { repository.loadOlder() }
            runCurrent()
            assertFalse(loading.isCompleted)
            assertTrue(repository.delete("m2"))
            gate.complete(Unit)
            runCurrent()
            assertTrue(loading.await())
            assertEquals((0 until 60).map { "m$it" }.filter { it != "m2" }, repository.messages.value.map { it.id })
            assertEquals(59, repository.messages.value.size)
            assertEquals("m0", repository.messages.value.first().id)
            assertEquals(59, repository.totalCount.value)
            assertFalse(repository.hasOlder.value)
            assertNull(raw.findById("room-a", "m2"))
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `older page after gated reaction is reloaded with the persisted reaction`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val (_, _, _, raw) = seededRoom()
            val gate = CompletableDeferred<Unit>()
            val armed = AtomicBoolean(true)
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = raw,
                isConnected = { true },
                storageDispatcher = dispatcher,
                olderPageGate = { if (armed.compareAndSet(true, false)) gate.await() },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            val loading = async { repository.loadOlder() }
            runCurrent()
            assertFalse(loading.isCompleted)
            assertTrue(repository.react("m2", "👍"))
            gate.complete(Unit)
            runCurrent()
            assertTrue(loading.await())
            val loaded = repository.messages.value.first { it.id == "m2" }
            assertEquals(mapOf("👍" to 1), loaded.reactions)
            assertEquals(mapOf("👍" to 1), raw.findById("room-a", "m2")?.reactions)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `older page after gated mark read is reloaded with persisted read status`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val (_, _, _, raw) = seededRoom()
            val gate = CompletableDeferred<Unit>()
            val armed = AtomicBoolean(true)
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = raw,
                isConnected = { true },
                storageDispatcher = dispatcher,
                olderPageGate = { if (armed.compareAndSet(true, false)) gate.await() },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            val loading = async { repository.loadOlder() }
            runCurrent()
            assertFalse(loading.isCompleted)
            repository.markRead()
            runCurrent()
            assertEquals(0, repository.unread.value)
            gate.complete(Unit)
            runCurrent()
            assertTrue(loading.await())
            assertEquals(MessageStatus.Read, repository.messages.value.first { it.id == "m2" }.status)
            assertEquals(MessageStatus.Read, raw.findById("room-a", "m2")?.status)
            assertEquals(0, repository.unread.value)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `room switch and clear invalidate in-flight older pages`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val (_, _, _, raw) = seededRoom()
            val gates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
            val calls = AtomicInteger(0)
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = raw,
                isConnected = { true },
                storageDispatcher = dispatcher,
                olderPageGate = {
                    val index = calls.getAndIncrement()
                    if (index < gates.size) gates[index].await()
                },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            val loading = async { repository.loadOlder() }
            runCurrent()
            assertFalse(loading.isCompleted)
            repository.switchRoom("room-b")
            runCurrent()
            assertEquals("room-b", repository.historyRoom.value)
            assertTrue(repository.messages.value.isEmpty())
            gates[0].complete(Unit)
            runCurrent()
            assertFalse(loading.await())
            assertTrue(repository.messages.value.isEmpty())
            assertFalse(repository.hasOlder.value)

            repository.switchRoom("room-a")
            runCurrent()
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })
            val clearRace = async { repository.loadOlder() }
            runCurrent()
            assertFalse(clearRace.isCompleted)
            repository.clear()
            runCurrent()
            assertTrue(repository.messages.value.isEmpty())
            assertFalse(repository.hasOlder.value)
            gates[1].complete(Unit)
            runCurrent()
            assertFalse(clearRace.await())
            assertTrue(repository.messages.value.isEmpty())
            assertFalse(repository.hasOlder.value)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending read boundary keeps messages received after mark read unread across retry and restart`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertTrue(writerStore.save("room-a", listOf(seedMessage("base").copy(sentAtMillis = 500L))))
            val roomDir = root.listFiles()!!.single { it.isDirectory }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            var rejected = false
            val gated = object : PagedMessageStore by store {
                override fun clearPending(roomId: String): Boolean {
                    if (rejected) return store.clearPending(roomId)
                    rejected = true
                    return false
                }
            }
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = gated,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            transport.deliver(ChatMessageWire(id = "a", text = "alpha", sentAtMillis = 5_000L, senderId = "peer"))
            runCurrent()
            assertEquals(1, repository.unread.value)
            repository.markRead()
            runCurrent()
            assertEquals(0, repository.unread.value)
            assertEquals(MessageStatus.Read, repository.messages.value.single { it.id == "a" }.status)
            assertTrue(transport.sent.any { it is ChatAck && it.id == "a" && it.read })

            transport.deliver(ChatMessageWire(id = "b", text = "beta", sentAtMillis = 5_001L, senderId = "peer"))
            runCurrent()
            assertEquals(1, repository.unread.value)
            assertEquals(MessageStatus.Delivered, repository.messages.value.single { it.id == "b" }.status)
            assertTrue(transport.sent.any { it is ChatAck && it.id == "b" && !it.read })

            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            repository.activateRoom()
            runCurrent()
            assertTrue(rejected)
            repository.flushNow()
            runCurrent()
            assertNull(repository.historyIssue.value)
            assertEquals(1, repository.unread.value)
            assertEquals(MessageStatus.Read, repository.messages.value.single { it.id == "a" }.status)
            assertEquals(MessageStatus.Delivered, repository.messages.value.single { it.id == "b" }.status)
            assertEquals(MessageStatus.Read, repository.messages.value.single { it.id == "base" }.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", "a")?.status)
            assertEquals(MessageStatus.Delivered, store.findById("room-a", "b")?.status)
            assertTrue(store.loadPendingChanges("room-a")?.messages.orEmpty().isEmpty())
            assertTrue(store.loadPendingChanges("room-a")?.markAllRead == false)
            repository.close()

            val restartedStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val restarted = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = restartedStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            restarted.start()
            restarted.switchRoom("room-a")
            runCurrent()
            assertEquals(1, restarted.unread.value)
            assertEquals(MessageStatus.Read, restarted.messages.value.single { it.id == "a" }.status)
            assertEquals(MessageStatus.Delivered, restarted.messages.value.single { it.id == "b" }.status)
            restarted.markRead()
            runCurrent()
            assertEquals(0, restarted.unread.value)
            assertEquals(MessageStatus.Read, restartedStore.findById("room-a", "b")?.status)
            val reopened = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals(MessageStatus.Read, reopened.findById("room-a", "a")?.status)
            assertEquals(MessageStatus.Read, reopened.findById("room-a", "b")?.status)
            restarted.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `legacy pending mark all read stays room wide for records it contained`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertTrue(store.save("room-a", listOf(seedMessage("base").copy(sentAtMillis = 500L))))
            val a = seedMessage("a").copy(sentAtMillis = 5_000L)
            val b = seedMessage("b").copy(sentAtMillis = 5_001L)
            assertTrue(store.savePendingChanges("room-a", PendingChanges(messages = listOf(a, b), markAllRead = true, readIds = null)))
            val loadedPending = store.loadPendingChanges("room-a")
            assertEquals(true, loadedPending?.markAllRead)
            assertNull(loadedPending?.readIds)
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertNull(repository.historyIssue.value)
            assertEquals(0, repository.unread.value)
            assertTrue(repository.messages.value.all { it.status == MessageStatus.Read })
            assertEquals(MessageStatus.Read, store.findById("room-a", "a")?.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", "b")?.status)
            assertTrue(store.findById("room-a", "base")?.status == MessageStatus.Read)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delivery acknowledgement arriving before send resumes survives completion and reload`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = AckingTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            transport.ackOnText = true
            val message = repository.send("ack before resume")
            assertNotNull(message)
            assertEquals(MessageStatus.Read, message?.status)
            assertEquals(MessageStatus.Read, repository.messages.value.single().status)
            assertEquals(MessageStatus.Read, store.findById("room-a", message!!.id)?.status)
            val reopened = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals(MessageStatus.Read, reopened.findById("room-a", message.id)?.status)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `delivered acknowledgement before retry and photo completion is not downgraded`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = AckingTransport()
            var nextId = 0
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "out-${nextId++}" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
                imageValidator = { true },
                imageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()

            transport.failText = true
            val failed = repository.send("retry me")
            assertEquals(MessageStatus.Failed, failed?.status)
            assertEquals(MessageStatus.Failed, store.findById("room-a", failed!!.id)?.status)
            transport.failText = false
            transport.ackOnText = true
            assertTrue(repository.retry(failed.id))
            assertEquals(MessageStatus.Read, repository.messages.value.single { it.id == failed.id }.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", failed.id)?.status)

            transport.ackOnText = false
            transport.ackOnPhotoChunk = true
            val photo = repository.sendImage("AQID", caption = "pic")
            assertNotNull(photo)
            assertEquals(MessageStatus.Read, photo?.status)
            val photoId = requireNotNull(photo).id
            assertEquals(MessageStatus.Read, repository.messages.value.single { it.id == photoId }.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", photoId)?.status)
            val reopened = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals(MessageStatus.Read, reopened.findById("room-a", failed.id)?.status)
            assertEquals(MessageStatus.Read, reopened.findById("room-a", photoId)?.status)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `recovered incomplete photo outside latest page expires without a read receipt`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { seedMessage("m$it").copy(imagePending = it == 0, sentAtMillis = it.toLong()) }
            assertTrue(store.save("room-a", seeded))
            val repository = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            repository.markRead()
            assertEquals(1, repository.unread.value)
            assertTrue(repository.messages.value.none { it.id == "m0" })
            advanceTimeBy(121_000)
            runCurrent()
            assertEquals(0, repository.unread.value)
            repository.close()
            val reopened = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals(0, reopened.unreadCount("room-a"))
            assertEquals(MessageStatus.Failed, reopened.findById("room-a", "m0")?.status)
            assertTrue(reopened.findReadReceiptTargets("room-a").none { it.first == "m0" })
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `markRead excludes incomplete photo after reopen and outside latest page`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                if (index == 2) {
                    seedMessage("m2").copy(
                        sentAtMillis = 1_000L + index,
                        senderKey = "peer-key",
                        imagePending = true,
                    )
                } else {
                    seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
                }
            }
            assertTrue(store.save("room-a", seeded))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })

            repository.markRead()
            runCurrent()
            assertEquals(MessageStatus.Delivered, store.findById("room-a", "m2")?.status)
            assertEquals(true, store.findById("room-a", "m2")?.imagePending)
            assertEquals(MessageStatus.Read, store.findById("room-a", "m10")?.status)
            assertEquals("incomplete photo outside the page stays unread", 1, repository.unread.value)
            repository.close()

            val reopenedStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val reopenedTransport = TestTransport()
            val reopened = ChatRepository(
                transport = reopenedTransport,
                scope = backgroundScope,
                store = reopenedStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
                imageDispatcher = dispatcher,
                imageValidator = { true },
            )
            reopened.start()
            reopened.switchRoom("room-a")
            runCurrent()
            reopened.markRead()
            runCurrent()
            assertEquals(MessageStatus.Delivered, reopenedStore.findById("room-a", "m2")?.status)
            assertEquals(1, reopened.unread.value)

            // After loading the older page the incomplete header is still excluded.
            assertTrue(reopened.loadOlder())
            assertTrue(reopened.messages.value.first { it.id == "m2" }.hasIncompleteImage)
            reopened.markRead()
            runCurrent()
            assertEquals(MessageStatus.Delivered, reopenedStore.findById("room-a", "m2")?.status)
            assertEquals(1, reopened.unread.value)

            // Completing the photo must not emit a Read receipt while it was incomplete.
            reopenedTransport.deliver(
                ChatMessageWire(
                    id = "m2",
                    text = "seed",
                    sentAtMillis = 1_002L,
                    imageChunks = 1,
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            runCurrent()
            assertEquals("retry header restarts assembly", 1, reopened.pendingImageCount())
            reopenedTransport.deliver(
                ChatImageChunk(
                    messageId = "m2",
                    index = 0,
                    total = 1,
                    data = "AQID",
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            runCurrent()
            assertTrue(
                "assembled photo must not be confirmed Read before being visible",
                reopenedTransport.sent.filterIsInstance<ChatAck>().none { it.id == "m2" && it.read },
            )
            assertEquals("AQID", reopenedStore.findById("room-a", "m2")?.imageBase64)
            assertEquals(MessageStatus.Delivered, reopenedStore.findById("room-a", "m2")?.status)

            reopened.markRead()
            runCurrent()
            assertEquals(MessageStatus.Read, reopenedStore.findById("room-a", "m2")?.status)
            assertEquals(0, reopened.unread.value)
            // Stored history is not acknowledged inline, but reconnect replay
            // must recover the Read receipt from the persisted record.
            reopened.resendReadReceipts()
            runCurrent()
            assertTrue(reopenedTransport.sent.any { it is ChatAck && it.id == "m2" && it.read })
            reopened.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `new incoming message waits behind delayed room read commit`() = runTest {
        val dispatcher = installMainDispatcher()
        val gated = GatedPagedStore(
            EncryptedMessageStore(
                file = File(folder.root, "history.enc"),
                cipher = TestCipher(),
                roomDirectory = File(folder.root, "chat-history"),
            ),
        )
        try {
            assertTrue(gated.save("room-a", listOf(seedMessage("before"))))
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = gated,
                isConnected = { true },
            )
            repository.start()
            repository.switchRoom("room-a")
            awaitReal { repository.messages.value.map { it.id } == listOf("before") }

            gated.armMarkAll.set(true)
            val read = backgroundScope.launch { repository.markRead() }
            gated.markAllEntered.await()
            val incoming = backgroundScope.launch {
                transport.deliver(
                    ChatMessageWire(
                        id = "during-read",
                        text = "arrived during read commit",
                        sentAtMillis = 2_000L,
                        senderId = "peer",
                    ),
                )
            }
            runCurrent()

            assertFalse(
                "new frame is held until the bulk read boundary is durable",
                repository.messages.value.any { it.id == "during-read" },
            )
            assertFalse(read.isCompleted)
            gated.releaseMarkAll.countDown()
            awaitReal { read.isCompleted && incoming.isCompleted && repository.messages.value.any { it.id == "during-read" } }

            assertEquals(MessageStatus.Read, gated.findById("room-a", "before")?.status)
            assertEquals(MessageStatus.Delivered, gated.findById("room-a", "during-read")?.status)
            assertEquals(1, repository.unread.value)
            repository.close()
        } finally {
            gated.releaseMarkAll.countDown()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pending mark read never marks stored incomplete photo`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                if (index == 2) {
                    seedMessage("m2").copy(
                        sentAtMillis = 1_000L + index,
                        senderKey = "peer-key",
                        imagePending = true,
                    )
                } else {
                    seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
                }
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)

            // A pending record accepted while history is unreadable keeps overlay mode active.
            transport.deliver(
                ChatMessageWire(id = "pending-0", text = "pending", sentAtMillis = 5_000L, senderId = "peer"),
            )
            runCurrent()
            assertTrue(repository.messages.value.any { it.id == "pending-0" })

            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)

            repository.markRead()
            runCurrent()
            assertEquals(true, store.loadPendingChanges("room-a")?.markAllRead)

            cipher.failOnEncryptNumber = null
            repository.flushNow()
            runCurrent()
            assertNull(repository.historyIssue.value)
            assertEquals(MessageStatus.Delivered, store.findById("room-a", "m2")?.status)
            assertEquals(true, store.findById("room-a", "m2")?.imagePending)
            assertEquals(MessageStatus.Read, store.findById("room-a", "m0")?.status)
            assertEquals(MessageStatus.Read, store.findById("room-a", "pending-0")?.status)
            val page = store.openRoom("room-a", 10) as HistoryLoad.Loaded
            assertEquals(1, page.unreadCount)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `duplicate during activation preserves stored read status and attachment`() = runTest {
        installMainDispatcher()
        val ioExecutor = Executors.newFixedThreadPool(4)
        val storage = ioExecutor.asCoroutineDispatcher()
        val repoScope = CoroutineScope(storage + SupervisorJob())
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val raw = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val baseText = ChatMessage(
                id = "dup-text",
                text = "stored",
                sentAtMillis = 1_000L,
                isMine = false,
                status = MessageStatus.Read,
                senderId = "peer",
                senderName = "Peer",
                senderKey = "peer-key",
            )
            val basePhoto = ChatMessage(
                id = "dup-photo",
                text = "caption",
                sentAtMillis = 1_000L,
                isMine = false,
                status = MessageStatus.Read,
                senderId = "peer",
                senderName = "Peer",
                senderKey = "peer-key",
                imageBase64 = "AQID",
            )
            assertTrue(raw.save("room-a", listOf(baseText, basePhoto)))
            val gated = GatedOpenStore(raw).apply { arm.set(true) }
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = repoScope,
                clock = { 5_000L },
                store = gated,
                isConnected = { true },
                imageValidator = { true },
                imageDispatcher = storage,
                storageDispatcher = storage,
            )
            repository.start()
            repository.switchRoom("room-a")
            assertTrue("activation did not reach gated openRoom", gated.entered.await(5, TimeUnit.SECONDS))

            transport.deliver(
                ChatMessageWire(
                    id = "dup-text",
                    text = "stored",
                    sentAtMillis = 1_000L,
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            transport.deliver(
                ChatMessageWire(
                    id = "dup-photo",
                    text = "caption",
                    sentAtMillis = 1_000L,
                    imageChunks = 2,
                    senderId = "peer",
                    senderKey = "peer-key",
                ),
            )
            fun duplicatePhotoAcked(): Boolean = transport.sent.any { it is ChatAck && it.id == "dup-photo" && it.read }
            transport.awaitSent(5_000) { it is ChatAck && it.id == "dup-photo" && it.read }
            assertTrue(
                "duplicates during pending activation must be answered from the stored record",
                duplicatePhotoAcked(),
            )
            gated.release.countDown()
            awaitStoreCondition(gated, 5_000) {
                raw.findById("room-a", "dup-text")?.status == MessageStatus.Read &&
                    raw.findById("room-a", "dup-photo")?.imageBase64 == "AQID"
            }
            runCurrent()
            assertEquals(MessageStatus.Read, raw.findById("room-a", "dup-text")?.status)
            val storedPhoto = raw.findById("room-a", "dup-photo")
            assertEquals("AQID", storedPhoto?.imageBase64)
            assertEquals(MessageStatus.Read, storedPhoto?.status)
            assertEquals(false, storedPhoto?.imagePending)
            val page = raw.openRoom("room-a", 10) as HistoryLoad.Loaded
            assertEquals(2, page.totalCount)
            repository.flushNow()
            repository.close()
        } finally {
            repoScope.cancel()
            shutdownAndWait(ioExecutor)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `verified duplicate becomes eligible for immediate read after restart`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val store = EncryptedMessageStore(
                file = File(folder.root, "history.enc"),
                cipher = TestCipher(),
                roomDirectory = File(folder.root, "chat-history"),
            )
            val saved = seedMessage("verified").copy(senderKey = "key", status = MessageStatus.Delivered)
            assertTrue(store.save("room", listOf(saved)))
            val transport = TestTransport()
            val chat = ChatRepository(transport, backgroundScope, store = store, isConnected = { true }, storageDispatcher = dispatcher)
            chat.start()
            chat.switchRoom("room")
            runCurrent()
            transport.deliver(
                ChatMessageWire(
                    id = saved.id,
                    senderId = saved.senderId,
                    senderKey = "key",
                    text = saved.text,
                    sentAtMillis = saved.sentAtMillis,
                ),
            )
            runCurrent()
            chat.markRead()
            runCurrent()
            assertEquals(1, transport.sent.filterIsInstance<ChatAck>().count { it.id == saved.id && it.read })
            chat.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `empty recovery pages before target is recovered for stored message after process restart`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 120).map { index ->
                if (index == 50) {
                    seedMessage("m2").copy(
                        sentAtMillis = 1_000L + index,
                        status = MessageStatus.Read,
                        senderKey = "peer-key",
                    )
                } else if (index < 50) {
                    seedMessage("old$index").copy(sentAtMillis = 1_000L + index, senderId = null, status = MessageStatus.Read)
                } else {
                    seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
                }
            }
            assertTrue(store.save("room-a", seeded))
            val transport = TestTransport()
            val receiver = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            receiver.start()
            receiver.switchRoom("room-a")
            runCurrent()
            assertTrue("m2 must be outside the latest page", receiver.messages.value.none { it.id == "m2" })

            receiver.resendReadReceipts()
            runCurrent()
            assertTrue(
                "stored Read receipt outside the loaded page must be replayed",
                transport.sent.filterIsInstance<ChatAck>().count { it.id == "m2" && it.read && it.to == "peer" } == 1,
            )
            receiver.close()

            // Sender side: Delivered (not just Sent/Failed) is replayed so the receiver
            // can answer with its stored Read state even after a process restart.
            val senderStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val delivered = ChatMessage(
                id = "mine-delivered",
                text = "hello",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Failed,
                recipientKey = "peer|peer-key",
            )
            assertTrue(
                senderStore.save(
                    "room-b",
                    (0 until 120).map { index ->
                        if (index == 50) {
                            delivered
                        } else {
                            delivered.copy(
                                id = "r$index",
                                sentAtMillis = 950L + index,
                                status = MessageStatus.Read,
                            )
                        }
                    },
                ),
            )
            val senderTransport = TestTransport()
            val sender = ChatRepository(
                transport = senderTransport,
                scope = backgroundScope,
                store = senderStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
                currentPeerKey = { "peer|peer-key" },
            )
            sender.start()
            sender.switchRoom("room-b")
            runCurrent()
            sender.retryFailed(sinceMillis = 0L)
            runCurrent()
            assertTrue(senderTransport.sent.count { it is ChatMessageWire && it.id == "mine-delivered" } == 1)
            assertEquals(MessageStatus.Sent, senderStore.findById("room-b", "mine-delivered")?.status)
            sender.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `lost read receipt is recovered for stored message after process restart`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                if (index == 2) {
                    seedMessage("m2").copy(
                        sentAtMillis = 1_000L + index,
                        status = MessageStatus.Read,
                        senderKey = "peer-key",
                    )
                } else {
                    seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
                }
            }
            assertTrue(store.save("room-a", seeded))
            val transport = TestTransport()
            val receiver = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            receiver.start()
            receiver.switchRoom("room-a")
            runCurrent()
            assertTrue("m2 must be outside the latest page", receiver.messages.value.none { it.id == "m2" })

            receiver.resendReadReceipts()
            runCurrent()
            assertTrue(
                "stored Read receipt outside the loaded page must be replayed",
                transport.sent.filterIsInstance<ChatAck>().any { it.id == "m2" && it.read && it.to == "peer" },
            )
            receiver.close()

            // Sender side: Delivered (not just Sent/Failed) is replayed so the receiver
            // can answer with its stored Read state even after a process restart.
            val senderStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val delivered = ChatMessage(
                id = "mine-delivered",
                text = "hello",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Delivered,
                recipientKey = "peer|peer-key",
            )
            assertTrue(senderStore.save("room-b", listOf(delivered)))
            val senderTransport = TestTransport()
            val sender = ChatRepository(
                transport = senderTransport,
                scope = backgroundScope,
                store = senderStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
                currentPeerKey = { "peer|peer-key" },
            )
            sender.start()
            sender.switchRoom("room-b")
            runCurrent()
            sender.retryFailed(sinceMillis = 5_000L)
            runCurrent()
            assertTrue(senderTransport.sent.any { it is ChatMessageWire && it.id == "mine-delivered" })
            assertEquals(MessageStatus.Delivered, senderStore.findById("room-b", "mine-delivered")?.status)
            sender.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `connected retry runs after pending history publishes queued records`() = runTest {
        installMainDispatcher()
        val ioExecutor = Executors.newFixedThreadPool(4)
        val storage = ioExecutor.asCoroutineDispatcher()
        val repoScope = CoroutineScope(storage + SupervisorJob())
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val raw = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val queued = ChatMessage(
                id = "queued-1",
                text = "queued old",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Failed,
                recipientKey = "peer|peer-key",
            )
            val seeded = listOf(queued) + (1 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index)
            }
            assertTrue(raw.save("room-a", seeded))
            val gated = GatedOpenStore(raw).apply { arm.set(true) }
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = repoScope,
                clock = { 5_000L },
                store = gated,
                isConnected = { false },
                storageDispatcher = storage,
                currentPeerKey = { "peer|peer-key" },
            )
            repository.start()
            repository.switchRoom("room-a")
            repository.activateRoomAndResume(sinceMillis = 0L)
            assertTrue("activation did not reach gated openRoom", gated.entered.await(5, TimeUnit.SECONDS))
            assertTrue(
                "retry must wait until the pending history window is published",
                transport.sent.none { it is ChatMessageWire && it.id == "queued-1" },
            )
            gated.release.countDown()
            awaitStoreCondition(gated, 5_000) {
                transport.sent.any { it is ChatMessageWire && it.id == "queued-1" } &&
                    raw.findById("room-a", "queued-1")?.status == MessageStatus.Sent
            }
            assertEquals(MessageStatus.Sent, raw.findById("room-a", "queued-1")?.status)
            repository.flushNow()
            repository.close()
        } finally {
            repoScope.cancel()
            shutdownAndWait(ioExecutor)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `same reaction after room reopen does not increment aggregate`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val sender = seedMessage("react-1").copy(senderKey = "peer-key")
            val legacyCounts = seedMessage("legacy-react").copy(
                senderKey = "peer-key",
                reactions = mapOf("❤️" to 2),
            )
            assertTrue(store.save("room-a", listOf(sender, legacyCounts)))

            val firstTransport = TestTransport()
            val first = ChatRepository(
                transport = firstTransport,
                scope = backgroundScope,
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            first.start()
            first.switchRoom("room-a")
            runCurrent()
            firstTransport.deliver(Reaction(messageId = "react-1", emoji = "👍", senderId = "peer", senderName = "Peer"))
            runCurrent()
            assertEquals(1, first.messages.value.first { it.id == "react-1" }.reactions["👍"])
            first.close()

            val reopenedStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val reopenedTransport = TestTransport()
            val reopened = ChatRepository(
                transport = reopenedTransport,
                scope = backgroundScope,
                store = reopenedStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            reopened.start()
            reopened.switchRoom("room-a")
            runCurrent()
            reopenedTransport.deliver(Reaction(messageId = "react-1", emoji = "👍", senderId = "peer", senderName = "Peer"))
            runCurrent()
            assertEquals(1, reopened.messages.value.first { it.id == "react-1" }.reactions["👍"])
            assertEquals(1, reopenedStore.findById("room-a", "react-1")?.reactions?.get("👍"))

            // Old saved counters without keys keep their aggregate; a new keyed
            // reaction still increments exactly once.
            assertEquals(2, reopened.messages.value.first { it.id == "legacy-react" }.reactions["❤️"])
            reopenedTransport.deliver(Reaction(messageId = "legacy-react", emoji = "❤️", senderId = "peer", senderName = "Peer"))
            runCurrent()
            assertEquals(3, reopenedStore.findById("room-a", "legacy-react")?.reactions?.get("❤️"))
            reopened.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `concurrentOverlayAndFailedMigrationRetryKeepsPendingActive`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            var failMoves = true
            val store = EncryptedMessageStore(
                file = legacy,
                cipher = cipher,
                roomDirectory = root,
                rename = { from, to ->
                    if (failMoves && from.name.contains(".staging-")) {
                        false
                    } else {
                        AtomicFileWriter.atomicReplace(from, to)
                    }
                },
            )
            val plain = """
                {"roomId":"room-a","messages":[{"id":"legacy-0","text":"old record",
                "sentAtMillis":1000,"isMine":false,"status":"Delivered","senderId":"peer"}],
                "schemaVersion":1}
            """.trimIndent()
            legacy.writeBytes(cipher.encrypt(plain.toByteArray(Charsets.UTF_8)))
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            val transport = TestTransport()
            var nextId = 0
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                newId = { "out-${nextId++}" },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
                activationGate = {
                    gateEntered.complete(Unit)
                    gateRelease.await()
                },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertTrue(gateEntered.isCompleted)

            transport.deliver(
                ChatMessageWire(id = "x", text = "during activation", sentAtMillis = 5_000L, senderId = "peer"),
            )
            runCurrent()
            assertEquals(listOf("x"), store.loadPendingChanges("room-a")?.messages?.map { it.id })
            // Arm the next encryption so the post-publication migration retry fails.
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            gateRelease.complete(Unit)
            runCurrent()

            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertTrue(repository.messages.value.any { it.id == "x" })
            val queued = repository.send("accepted after failed retry")
            assertNotNull(queued)
            assertEquals(MessageStatus.Sent, queued?.status)
            assertEquals(setOf("x", "out-0"), store.loadPendingChanges("room-a")?.messages?.map { it.id }?.toSet())

            cipher.failOnEncryptNumber = null
            failMoves = false
            repository.flushNow()
            runCurrent()

            assertNull(repository.historyIssue.value)
            assertTrue(store.loadPendingChanges("room-a")?.messages.orEmpty().isEmpty())
            assertTrue(store.loadPendingChanges("room-a")?.deletedIds.orEmpty().isEmpty())
            assertNotNull(store.findById("room-a", "x"))
            assertNotNull(store.findById("room-a", "legacy-0"))
            assertEquals(MessageStatus.Sent, store.findById("room-a", "out-0")?.status)
            assertFalse("successful migration clears the legacy source", legacy.exists())
            assertTrue(repository.messages.value.any { it.id == "x" })
            assertTrue(repository.messages.value.any { it.id == "out-0" })
            val after = repository.send("after recovery")
            assertEquals(MessageStatus.Sent, after?.status)
            assertEquals(MessageStatus.Sent, store.findById("room-a", "out-1")?.status)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `mutation of stored record during gated activation is published and flushed`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
            }
            assertTrue(writerStore.save("room-a", seeded))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
                activationGate = {
                    gateEntered.complete(Unit)
                    gateRelease.await()
                },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertTrue(gateEntered.isCompleted)

            transport.deliver(ChatEdit(id = "m56", text = "edited during activation", senderId = "peer", senderKey = "peer-key"))
            transport.deliver(ChatDelete(id = "m55", senderId = "peer", senderKey = "peer-key"))
            runCurrent()
            assertTrue(store.loadPendingChanges("room-a")?.deletedIds.orEmpty().contains("m55"))

            gateRelease.complete(Unit)
            runCurrent()

            assertNull(repository.historyIssue.value)
            assertFalse(repository.messages.value.any { it.id == "m55" })
            assertEquals("edited during activation", repository.messages.value.first { it.id == "m56" }.text)
            assertEquals(59, repository.unread.value)
            assertEquals(59, repository.totalCount.value)
            assertTrue(store.loadPendingChanges("room-a")?.messages.orEmpty().isEmpty())
            assertNull(store.findById("room-a", "m55"))
            assertEquals("edited during activation", store.findById("room-a", "m56")?.text)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pendingReactivationKeepsChronologicalOrderAndUnreadAndTotalCount`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(HistoryIssue.Read, repository.historyIssue.value)
            transport.deliver(
                ChatMessageWire(id = "p0", text = "pending new", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)

            transport.deliver(ChatEdit(id = "m0", text = "edited old", senderId = "peer", senderKey = "peer-key"))
            runCurrent()
            assertEquals(
                "paged overlay must stay a delta without stored window rows",
                setOf("p0", "m0"),
                store.loadPendingChanges("room-a")?.messages?.map { it.id }?.toSet(),
            )

            cipher.failOnEncryptNumber = null
            val reopenedStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val reopened = ChatRepository(
                transport = TestTransport(),
                scope = backgroundScope,
                clock = { 5_000L },
                store = reopenedStore,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            reopened.start()
            reopened.switchRoom("room-a")
            runCurrent()

            val expectedIds = (10 until 60).map { "m$it" } + "p0"
            assertEquals(expectedIds, reopened.messages.value.map { it.id })
            assertEquals(61, reopened.unread.value)
            assertEquals(61, reopened.totalCount.value)
            assertNull(reopened.historyIssue.value)
            assertTrue(reopenedStore.loadPendingChanges("room-a")?.messages.orEmpty().isEmpty())
            val fresh = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals("edited old", fresh.findById("room-a", "m0")?.text)
            assertEquals(61, (fresh.openRoom("room-a", 10) as HistoryLoad.Loaded).totalCount)
            assertEquals(61, (fresh.openRoom("room-a", 10) as HistoryLoad.Loaded).unreadCount)
            reopened.close()
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pendingMarkAllReadKeepsStoredIncompletePhotoUnread`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                if (index == 2) {
                    seedMessage("m2").copy(
                        sentAtMillis = 1_000L + index,
                        senderKey = "peer-key",
                        imagePending = true,
                    )
                } else {
                    seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
                }
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            transport.deliver(
                ChatMessageWire(id = "p0", text = "pending", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)

            repository.markRead()
            runCurrent()

            assertEquals(1, repository.unread.value)
            assertTrue(store.loadPendingChanges("room-a")?.markAllRead == true)
            // Stored complete rows outside the window were logically read by the
            // room-wide markRead; deleting them must not consume the remaining
            // incomplete-photo unread count.
            transport.deliver(ChatDelete(id = "m1", senderId = "peer", senderKey = "peer-key"))
            runCurrent()
            assertEquals(1, repository.unread.value)
            assertTrue(repository.delete("m3"))
            assertEquals(1, repository.unread.value)
            cipher.failOnEncryptNumber = null
            repository.flushNow()
            runCurrent()
            assertEquals(MessageStatus.Delivered, store.findById("room-a", "m2")?.status)
            assertEquals(true, store.findById("room-a", "m2")?.imagePending)
            assertEquals(MessageStatus.Read, store.findById("room-a", "m0")?.status)
            assertNull(store.findById("room-a", "m1"))
            assertNull(store.findById("room-a", "m3"))
            assertEquals(MessageStatus.Read, store.findById("room-a", "p0")?.status)
            assertEquals(1, (store.openRoom("room-a", 10) as HistoryLoad.Loaded).unreadCount)
            assertEquals(1, repository.unread.value)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pendingMarkReadRetainsStoredUnreadOutsideWindow`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                if (index == 55) {
                    seedMessage("m55").copy(
                        sentAtMillis = 1_000L + index,
                        senderKey = "peer-key",
                        imagePending = true,
                    )
                } else {
                    seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
                }
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            transport.deliver(
                ChatMessageWire(id = "p0", text = "pending", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertEquals(61, repository.unread.value)

            repository.markRead()
            runCurrent()

            assertEquals(11, repository.unread.value)
            assertEquals(MessageStatus.Delivered, repository.messages.value.first { it.id == "m55" }.status)
            assertEquals(MessageStatus.Read, repository.messages.value.first { it.id == "p0" }.status)
            assertTrue(store.loadPendingChanges("room-a")?.markAllRead == false)

            cipher.failOnEncryptNumber = null
            repository.flushNow()
            runCurrent()
            assertEquals(11, (store.openRoom("room-a", 10) as HistoryLoad.Loaded).unreadCount)
            assertEquals(11, repository.unread.value)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pendingLoadOlderAppliesTombstonesEditsAndReactions`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            transport.deliver(
                ChatMessageWire(id = "p0", text = "pending", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)

            transport.deliver(ChatEdit(id = "m4", text = "edited-old", senderId = "peer", senderKey = "peer-key"))
            transport.deliver(ChatDelete(id = "m5", senderId = "peer", senderKey = "peer-key"))
            transport.deliver(Reaction(messageId = "m3", emoji = "👍", senderId = "peer"))
            runCurrent()

            assertTrue(repository.loadOlder())
            val ids = repository.messages.value.map { it.id }
            assertEquals((0 until 60).filter { it != 5 }.map { "m$it" } + "p0", ids)
            assertEquals("edited-old", repository.messages.value.first { it.id == "m4" }.text)
            assertEquals(mapOf("👍" to 1), repository.messages.value.first { it.id == "m3" }.reactions)
            assertEquals(60, repository.totalCount.value)
            assertTrue(repository.messages.value.none { it.id == "m5" })
            // Raw store still holds the old page until the overlay is flushed.
            assertEquals("seed", store.findById("room-a", "m4")?.text)
            assertNotNull(store.findById("room-a", "m5"))
            assertTrue(store.findById("room-a", "m3")?.reactions.isNullOrEmpty())

            cipher.failOnEncryptNumber = null
            repository.flushNow()
            runCurrent()
            assertEquals("edited-old", store.findById("room-a", "m4")?.text)
            assertNull(store.findById("room-a", "m5"))
            assertEquals(mapOf("👍" to 1), store.findById("room-a", "m3")?.reactions)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `pendingLoadOlderIsRetriedWhenFlushedDuringGate`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val gate = CompletableDeferred<Unit>()
            val armed = AtomicBoolean(true)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
                olderPageGate = { if (armed.compareAndSet(true, false)) gate.await() },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            transport.deliver(
                ChatMessageWire(id = "p0", text = "pending", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)

            transport.deliver(ChatEdit(id = "m4", text = "edited-old", senderId = "peer", senderKey = "peer-key"))
            transport.deliver(ChatDelete(id = "m5", senderId = "peer", senderKey = "peer-key"))
            runCurrent()

            val loading = async { repository.loadOlder() }
            runCurrent()
            assertFalse(loading.isCompleted)
            cipher.failOnEncryptNumber = null
            repository.flushNow()
            runCurrent()
            assertTrue(store.loadPendingChanges("room-a")?.messages.orEmpty().isEmpty())
            gate.complete(Unit)
            runCurrent()
            assertTrue(loading.await())
            assertEquals((0 until 60).filter { it != 5 }.map { "m$it" } + "p0", repository.messages.value.map { it.id })
            assertEquals("edited-old", repository.messages.value.first { it.id == "m4" }.text)
            assertTrue(repository.messages.value.none { it.id == "m5" })
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `duplicatePendingDeleteDoesNotDecrementUnreadTwice`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val writerStore = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val seeded = (0 until 60).map { index ->
                seedMessage("m$index").copy(sentAtMillis = 1_000L + index, senderKey = "peer-key")
            }
            assertTrue(writerStore.save("room-a", seeded))
            val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
            val manifest = File(roomDir, "manifest.enc")
            val goodManifest = manifest.readBytes()
            manifest.writeBytes(byteArrayOf(1, 2, 3, 4))
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val transport = TestTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            transport.deliver(
                ChatMessageWire(id = "p0", text = "pending", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            File(roomDir, "manifest.enc.bak").delete()
            manifest.writeBytes(goodManifest)
            cipher.failOnEncryptNumber = cipher.encryptCalls + 1
            repository.activateRoom()
            runCurrent()
            assertEquals(HistoryIssue.Save, repository.historyIssue.value)
            assertEquals(61, repository.unread.value)

            transport.deliver(ChatDelete(id = "m0", senderId = "peer", senderKey = "peer-key"))
            runCurrent()
            assertEquals(60, repository.unread.value)
            assertTrue(store.loadPendingChanges("room-a")?.deletedIds.orEmpty().contains("m0"))

            transport.deliver(ChatDelete(id = "m0", senderId = "peer", senderKey = "peer-key"))
            runCurrent()
            assertEquals(60, repository.unread.value)
            // A retried wire for a tombstoned record must not resurrect a ghost row,
            // increase unread or receive an acknowledgement.
            transport.deliver(
                ChatMessageWire(id = "m0", text = "seed", sentAtMillis = 5_000L, senderId = "peer", senderKey = "peer-key"),
            )
            runCurrent()
            assertTrue(repository.messages.value.none { it.id == "m0" })
            assertEquals(60, repository.unread.value)
            assertTrue(transport.sent.none { it is ChatAck && it.id == "m0" })
            assertTrue(store.loadPendingChanges("room-a")?.messages.orEmpty().none { it.id == "m0" })
            assertTrue(store.loadPendingChanges("room-a")?.deletedIds.orEmpty().contains("m0"))
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `delayedRetryFinishesBeforeDeleteAndReopen`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val own = ChatMessage(
                id = "mine-1",
                text = "delete me",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Sent,
                senderId = "local",
                recipientKey = "guest|peer-key",
            )
            assertTrue(store.save("room-a", listOf(own)))
            val transport = FakeTransport()
            val gate = CompletableDeferred<Unit>()
            transport.sendGate = gate
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
                currentPeerKey = { "guest|peer-key" },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(listOf("mine-1"), repository.messages.value.map { it.id })

            val retry = async { repository.retry("mine-1") }
            runCurrent()
            val delete = async { repository.delete("mine-1") }
            runCurrent()
            assertFalse(delete.isCompleted)
            gate.complete(Unit)
            runCurrent()
            assertTrue(retry.await())
            assertTrue(delete.await())
            assertTrue(transport.sent.first() is ChatMessageWire)
            assertTrue(transport.sent.last() is ChatDelete)
            repository.close()
            val fresh = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertNull(fresh.findById("room-a", "mine-1"))
            assertTrue(fresh.pendingDeleteIntents().orEmpty().isEmpty())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test(timeout = 15_000)
    fun `deleteOwnMessageDuringRoomSwitchStillRemovesOriginalRoomRecord`() = runTest {
        val dispatcher = installMainDispatcher()
        try {
            val root = File(folder.root, "chat-history")
            val legacy = File(folder.root, "history.enc")
            val cipher = TestCipher()
            val store = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            val own = ChatMessage(
                id = "mine-1",
                text = "delete me",
                sentAtMillis = 1_000L,
                isMine = true,
                status = MessageStatus.Sent,
                senderId = "local",
                recipientKey = "guest|peer-key",
            )
            assertTrue(store.save("room-a", listOf(own)))
            val transport = DeleteGateTransport()
            val repository = ChatRepository(
                transport = transport,
                scope = backgroundScope,
                clock = { 5_000L },
                store = store,
                isConnected = { true },
                storageDispatcher = dispatcher,
                currentPeerKey = { "guest|peer-key" },
            )
            repository.start()
            repository.switchRoom("room-a")
            runCurrent()
            assertEquals(listOf("mine-1"), repository.messages.value.map { it.id })

            val deleting = async { repository.delete("mine-1") }
            runCurrent()
            assertTrue(transport.deleteEntered.isCompleted)
            assertFalse(deleting.isCompleted)
            assertFalse(repository.retry("mine-1"))
            assertFalse(repository.edit("mine-1", "late"))
            assertTrue(transport.sent.isEmpty())

            repository.switchRoom("room-b")
            runCurrent()
            assertEquals("room-b", repository.historyRoom.value)
            transport.deleteGate.complete(Unit)
            runCurrent()

            assertTrue(deleting.await())
            assertNull(store.findById("room-a", "mine-1"))
            assertTrue(repository.messages.value.isEmpty())
            val fresh = EncryptedMessageStore(file = legacy, cipher = cipher, roomDirectory = root)
            assertEquals(0, (fresh.openRoom("room-a", 10) as? HistoryLoad.Loaded)?.totalCount ?: 0)
            repository.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class DeleteGateTransport :
        RoomTransport,
        PeerTargetedRoomTransport {
        private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
        override val incoming: Flow<Message> = flow
        val sent = CopyOnWriteArrayList<Message>()
        val deleteEntered = CompletableDeferred<Unit>()
        val deleteGate = CompletableDeferred<Unit>()
        var blockDelete = true

        override suspend fun send(message: Message) {
            send(message, targeted = false)
        }

        override suspend fun sendToPeer(message: Message, recipientKey: String) {
            assertEquals("guest|peer-key", recipientKey)
            send(message, targeted = true)
        }

        private suspend fun send(message: Message, targeted: Boolean) {
            if (blockDelete && message is ChatDelete) {
                assertTrue("delete must use the peer-targeted transport entry point", targeted)
                deleteEntered.complete(Unit)
                deleteGate.await()
            }
            if (message is ChatMessageWire) assertTrue(targeted)
            sent += message
        }
    }

    private fun shutdownAndWait(executor: java.util.concurrent.ExecutorService) {
        executor.shutdownNow()
        assertTrue("storage executor did not terminate", executor.awaitTermination(5, TimeUnit.SECONDS))
    }

    private suspend fun TestScope.awaitStoreCondition(
        store: GatedOpenStore,
        timeoutMs: Long = 5_000L,
        condition: () -> Boolean,
    ) {
        withContext(Dispatchers.IO) {
            withTimeout(timeoutMs) {
                while (!condition()) store.writeSignals.receive()
            }
        }
        runCurrent()
    }

    private suspend fun TestScope.awaitReal(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            runCurrent()
            if (System.nanoTime() > deadline) throw AssertionError("condition was not met in ${timeoutMs}ms")
            withContext(Dispatchers.IO) { delay(5) }
        }
        runCurrent()
    }

    private suspend fun seededRoom(): SeededRoom {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val cipher = TestCipher()
        val raw = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        val seeded = (0 until 60).map { index ->
            seedMessage("m$index").copy(sentAtMillis = 1_500L + index)
        }
        assertTrue(raw.save("room-a", seeded))
        return SeededRoom(root, legacyFile, cipher, raw)
    }

    private data class SeededRoom(
        val root: File,
        val legacyFile: File,
        val cipher: TestCipher,
        val raw: EncryptedMessageStore,
    )

    private class GatedPagedStore(private val delegate: PagedMessageStore) : PagedMessageStore by delegate {
        val arm = AtomicBoolean(false)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val armMarkAll = AtomicBoolean(false)
        val markAllEntered = CompletableDeferred<Unit>()
        val releaseMarkAll = CountDownLatch(1)

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            if (arm.compareAndSet(true, false)) {
                entered.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
            }
            return delegate.upsertMessages(roomId, messages)
        }

        override fun markAllRead(roomId: String): Boolean {
            if (armMarkAll.compareAndSet(true, false)) {
                markAllEntered.complete(Unit)
                releaseMarkAll.await(5, TimeUnit.SECONDS)
            }
            return delegate.markAllRead(roomId)
        }
    }

    private class GatedOpenStore(private val delegate: PagedMessageStore) : PagedMessageStore by delegate {
        val arm = AtomicBoolean(false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writeSignals = Channel<Unit>(Channel.UNLIMITED)

        override fun openRoom(roomId: String, limit: Int): HistoryLoad {
            if (arm.compareAndSet(true, false)) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            return delegate.openRoom(roomId, limit)
        }

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            val saved = delegate.upsertMessages(roomId, messages)
            if (saved) writeSignals.trySend(Unit)
            return saved
        }

        override fun markRead(roomId: String, ids: Set<String>): Boolean {
            val saved = delegate.markRead(roomId, ids)
            if (saved) writeSignals.trySend(Unit)
            return saved
        }

        override fun markAllRead(roomId: String): Boolean {
            val saved = delegate.markAllRead(roomId)
            if (saved) writeSignals.trySend(Unit)
            return saved
        }

        override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
            val saved = delegate.savePendingChanges(roomId, changes)
            if (saved) writeSignals.trySend(Unit)
            return saved
        }
    }

    private class AckingTransport : RoomTransport {
        private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
        override val incoming: Flow<Message> = flow
        val sent = mutableListOf<Message>()
        var failText = false
        var ackOnText = false
        var ackOnPhotoChunk = false

        override suspend fun send(message: Message) {
            sent += message
            if (message is ChatMessageWire) {
                if (failText) throw IllegalStateException("injected transport failure")
                if (ackOnText) {
                    flow.emit(ChatAck(id = message.id, read = true, senderId = "peer", to = "local"))
                    yield()
                }
            }
            if (message is dev.trainchat.proto.ChatImageChunk && ackOnPhotoChunk) {
                flow.emit(ChatAck(id = message.messageId, read = true, senderId = "peer", to = "local"))
                yield()
            }
        }
    }

    private class PendingCaptureStore : MessageStore {
        var pending = PendingChanges()

        override fun load(roomId: String): List<ChatMessage> = emptyList()
        override fun loadOutcome(roomId: String): HistoryLoad = HistoryLoad.Error
        override fun save(roomId: String, messages: List<ChatMessage>): Boolean = false
        override fun clear(): Boolean = true
        override fun loadPendingChanges(roomId: String): PendingChanges = pending
        override fun savePendingChanges(roomId: String, changes: PendingChanges): Boolean {
            pending = changes
            return true
        }
        override fun clearPending(roomId: String): Boolean {
            pending = PendingChanges()
            return true
        }
    }

    private fun ChatMessage.isUnreadForTest(): Boolean = !isMine && !isSystem && status != MessageStatus.Read

    private fun seedMessage(id: String) = ChatMessage(
        id = id,
        text = "seed",
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
        senderName = "Peer",
    )

    private class TestTransport : RoomTransport {
        private val flow = MutableSharedFlow<Message>(extraBufferCapacity = 64)
        override val incoming: Flow<Message> = flow

        // Реестр/коллектор M-04 пишут с реальных потоков хранилища.
        val sent = CopyOnWriteArrayList<Message>()
        private val sentEvents = Channel<Message>(Channel.UNLIMITED)

        suspend fun deliver(message: Message) {
            flow.emit(message)
        }

        override suspend fun send(message: Message) {
            sent += message
            sentEvents.send(message)
        }

        suspend fun awaitSent(timeoutMs: Long, condition: (Message) -> Boolean) {
            withContext(Dispatchers.IO) {
                withTimeout(timeoutMs) {
                    if (sent.any(condition)) return@withTimeout
                    while (true) {
                        if (condition(sentEvents.receive())) return@withTimeout
                    }
                }
            }
        }
    }

    private class TestCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var encryptCalls = 0
        var failOnEncryptNumber: Int? = null

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            if (failOnEncryptNumber == encryptCalls) throw IllegalStateException("injected encrypt failure")
            return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }

        override fun decrypt(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty() || bytes[0] != key) throw AEADBadTagException("bad ciphertext")
            return bytes.copyOfRange(1, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun resetKey() = Unit
    }
}
