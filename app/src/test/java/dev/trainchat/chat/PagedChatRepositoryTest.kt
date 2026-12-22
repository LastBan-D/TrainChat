package dev.trainchat.chat

import dev.trainchat.data.AtomicFileWriter
import dev.trainchat.data.EncryptedMessageStore
import dev.trainchat.data.HistoryFileCipher
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.ChatAck
import dev.trainchat.proto.ChatEdit
import dev.trainchat.proto.ChatMessageWire
import dev.trainchat.proto.Message
import dev.trainchat.test.installMainDispatcher
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
class PagedChatRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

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
            assertEquals(120, repository.unread.value)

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

                override fun onOlderHistoryLoaded(
                    older: List<ChatMessage>,
                    oldestCursor: Long?,
                    hasOlder: Boolean,
                    totalCount: Int,
                ): List<ChatMessage> = flow.value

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

            // Legacy boolean read overlays keep covering records they already contained.
            assertNull(store.pending.readIds)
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
            runCurrent()
            assertTrue("mutation did not reach storage", gated.entered.await(5, TimeUnit.SECONDS))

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
            ioExecutor.shutdownNow()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `older page after gated delete is discarded and reloaded without the deleted record`() = runTest {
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
            assertFalse("stale page must be discarded", loading.await())
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })
            assertTrue(repository.hasOlder.value)
            assertNull(raw.findById("room-a", "m2"))

            assertTrue(repository.loadOlder())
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
            assertFalse(loading.await())
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })

            assertTrue(repository.loadOlder())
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
            assertFalse(loading.await())
            assertEquals((10 until 60).map { "m$it" }, repository.messages.value.map { it.id })

            assertTrue(repository.loadOlder())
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

    private suspend fun TestScope.awaitReal(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!condition()) {
            runCurrent()
            if (System.nanoTime() > deadline) throw AssertionError("condition was not met in ${timeoutMs}ms")
            Thread.sleep(5)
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
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
            if (arm.compareAndSet(true, false)) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            return delegate.upsertMessages(roomId, messages)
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
        val sent = mutableListOf<Message>()

        suspend fun deliver(message: Message) {
            flow.emit(message)
        }

        override suspend fun send(message: Message) {
            sent += message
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
