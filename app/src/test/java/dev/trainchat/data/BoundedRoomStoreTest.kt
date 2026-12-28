package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.FutureTask
import javax.crypto.AEADBadTagException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BoundedRoomStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    @Test
    fun `valid photo from another room cannot replace an attachment`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val writer = store(root, cipher)
        assertTrue(writer.save("room-a", listOf(message(0))))
        val original = root.walkTopDown().single { it.name.startsWith("att-") }
        val saved = original.readBytes()
        assertTrue(writer.save("room-b", listOf(message(10))))
        val other = root.walkTopDown().single { it.name.startsWith("att-") && it != original }
        original.writeBytes(other.readBytes())
        assertEquals(HistoryLoad.Error, store(root, cipher).openRoom("room-a", 10))
        assertEquals(message(10), store(root, cipher).findById("room-b", "m10"))
        original.writeBytes(saved)
        assertEquals(message(0), store(root, cipher).findById("room-a", "m0"))
    }

    @Test
    fun `paged reads keep stable order across ties edits deletes and reopen`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val messages = (0 until 130).map { index -> message(index) }
        val store = store(root, cipher)
        assertTrue(store.save(room, messages))

        val reader = store(root, cipher)
        val latest = reader.openRoom(room, 50) as HistoryLoad.Loaded
        assertEquals((80 until 130).map { "m$it" }, latest.messages.map { it.id })
        assertEquals(80L, latest.oldestCursor)
        assertTrue(latest.hasOlder)
        assertEquals(130, latest.totalCount)
        assertEquals(messages.count { it.isUnread() }, latest.unreadCount)
        assertEquals(messages[10], reader.findById(room, "m10"))

        val middle = reader.loadOlder(room, 80L, 50) as HistoryLoad.Loaded
        assertEquals((30 until 80).map { "m$it" }, middle.messages.map { it.id })
        assertEquals(30L, middle.oldestCursor)
        assertTrue(middle.hasOlder)

        val oldest = reader.loadOlder(room, 30L, 50) as HistoryLoad.Loaded
        assertEquals((0 until 30).map { "m$it" }, oldest.messages.map { it.id })
        assertFalse(oldest.hasOlder)

        val edited = messages[10].copy(text = "edited")
        assertTrue(reader.upsertMessages(room, listOf(edited)))
        val fetched = reader.findById(room, "m10")!!
        assertEquals("edited", fetched.text)
        assertEquals(messages[10].imageBase64, fetched.imageBase64)

        assertTrue(reader.deleteMessages(room, setOf("m5", "m120")))
        assertNull(reader.findById(room, "m5"))
        assertNull(reader.findById(room, "m120"))
        val afterDelete = reader.openRoom(room, 50) as HistoryLoad.Loaded
        assertEquals(128, afterDelete.totalCount)
        assertTrue(afterDelete.messages.none { it.id == "m5" || it.id == "m120" })

        val appended = message(130)
        assertTrue(reader.upsertMessages(room, listOf(appended)))
        val reopened = store(root, cipher)
        val all = reopened.load(room)
        assertEquals(129, all.size)
        val editedRecord = all.first { it.id == "m10" }
        assertEquals("edited", editedRecord.text)
        assertEquals(messages[10].imageBase64, editedRecord.imageBase64)
        assertTrue(all.none { it.id == "m5" || it.id == "m120" })
        assertEquals("m130", all.last().id)
        assertEquals(all, reopened.loadOutcome(room).let { (it as HistoryLoad.Loaded).messages })
    }

    @Test
    fun `cleanup failure preserves a committed replacement after reopening`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        var failScan = false
        var cancelScan = false
        val history = store(
            root,
            cipher,
            listFiles = { dir ->
                if (cancelScan && dir.name.startsWith("room-")) throw kotlinx.coroutines.CancellationException("cleanup")
                if (failScan && dir.name.startsWith("room-")) throw SecurityException("injected cleanup failure")
                dir.listFiles()
            },
        )
        assertTrue(history.save(room, listOf(message(0))))

        failScan = true
        val replacement = message(1).copy(imageBase64 = "replacement-image")
        assertTrue(history.save(room, listOf(replacement)))
        assertEquals(listOf(replacement), history.load(room))
        assertEquals(listOf(replacement), store(root, cipher).load(room))

        cancelScan = true
        val latest = listOf(message(10))
        assertThrows(kotlinx.coroutines.CancellationException::class.java) { history.save(room, latest) }
        assertEquals(latest, store(root, cipher).load(room))
    }

    @Test
    fun `manifest rename failure leaves a complete recoverable snapshot`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val history = BoundedRoomStore(
            root = root,
            legacyFile = File(folder.root, "history.enc"),
            cipher = cipher,
            legacyWriter = AtomicFileWriter(),
            manifestWriter = AtomicFileWriter(rename = { _, _ -> false }),
        )
        val messages = listOf(message(0), message(1))

        assertFalse(history.replaceAll(room, messages))
        assertEquals(messages, store(root, cipher).load(room))
    }

    @Test
    fun `successful edit reclaims files from a prior failed manifest replacement`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        var failRename = false
        val history = BoundedRoomStore(
            root = root,
            legacyFile = File(folder.root, "history.enc"),
            cipher = cipher,
            legacyWriter = AtomicFileWriter(),
            manifestWriter = AtomicFileWriter(rename = { from, to ->
                !failRename && AtomicFileWriter.atomicReplace(from, to)
            }),
        )
        val original = message(0)
        assertTrue(history.replaceAll(room, listOf(original)))
        failRename = true
        assertFalse(history.upsertMessages(room, listOf(original.copy(text = "abandoned", imageBase64 = "unused"))))

        failRename = false
        val edited = original.copy(text = "committed")
        assertTrue(history.upsertMessages(room, listOf(edited)))
        assertEquals(listOf(edited), store(root, cipher).load(room))
        val roomDir = root.listFiles()!!.single { it.name.startsWith("room-") }
        val files = roomDir.walkTopDown().filter { it.isFile }.map { it.name }.toList()
        assertEquals(1, files.count { it.startsWith("chunk-") })
        assertEquals(1, files.count { it.startsWith("index-") })
        assertEquals(1, files.count { it.startsWith("att-") })
    }

    @Test
    fun `mark read and failed-message lookup work across pages`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        val room = "room-a"
        val messages = (0 until 60).map { index ->
            when {
                index == 3 -> message(index, isMine = true, status = MessageStatus.Failed, sentAt = 500)
                index == 4 -> message(index, isMine = true, status = MessageStatus.Failed, sentAt = 900)
                else -> message(index)
            }
        }
        assertTrue(store.save(room, messages))

        assertTrue(store.markAllRead(room))
        val latest = store.openRoom(room, 20) as HistoryLoad.Loaded
        assertEquals(0, latest.unreadCount)
        assertEquals(MessageStatus.Read, store.findById(room, "m2")?.status)

        val failed = store.findRetryableMine(room, 600)
        assertEquals(listOf("m4"), failed.map { it.id })
    }

    @Test
    fun `partial mark read keeps unread flag of chunk mates outside target set`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        val room = "room-a"
        assertTrue(
            store.save(
                room,
                listOf(
                    message(0, isMine = true, status = MessageStatus.Sent),
                    message(1, isMine = false, status = MessageStatus.Delivered),
                    message(2, isMine = false, status = MessageStatus.Delivered),
                ),
            ),
        )

        assertTrue(store.markRead(room, setOf("m1")))

        val reopened = store(root, cipher)
        assertEquals(MessageStatus.Read, reopened.findById(room, "m1")?.status)
        assertEquals(MessageStatus.Delivered, reopened.findById(room, "m2")?.status)
        val loaded = reopened.openRoom(room, 10) as HistoryLoad.Loaded
        assertEquals(1, loaded.unreadCount)

        assertTrue(reopened.markAllRead(room))
        val afterAll = store(root, cipher).openRoom(room, 10) as HistoryLoad.Loaded
        assertEquals(0, afterAll.unreadCount)
        assertEquals(MessageStatus.Read, store(root, cipher).findById(room, "m2")?.status)
    }

    @Test
    fun `mark all read retires old mixed chunk after rewriting unread rows`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(
            store.save(
                room,
                listOf(
                    message(0, isMine = true, status = MessageStatus.Sent),
                    message(1, isMine = false, status = MessageStatus.Delivered),
                ),
            ),
        )
        val roomDir = File(root, "room-${digest(room)}")
        val originalChunk = roomDir.listFiles().orEmpty().single { it.name.startsWith("chunk-") }

        assertTrue(store.markAllRead(room))

        assertEquals(MessageStatus.Read, store.findById(room, "m1")?.status)
        assertFalse("old encrypted chunk must be unreferenced and deleted", originalChunk.exists())
        assertEquals(1, roomDir.listFiles().orEmpty().count { it.name.startsWith("chunk-") })
    }

    @Test
    fun `quarantined pending backup is an error rather than empty pending state`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = EncryptedMessageStore(
            file = File(folder.root, "history.enc"),
            cipher = cipher,
            roomDirectory = root,
        )
        val pendingFile = File(root, "history-${digest(room)}.pending.enc")
        pendingFile.parentFile?.mkdirs()
        File(pendingFile.parentFile, pendingFile.name + ".bak").writeBytes(cipher.encrypt(byteArrayOf(1, 2, 3)))

        assertNull("a quarantined overlay may contain the only accepted records", store.loadPendingChanges(room))
    }

    @Test
    fun `future manifest schema is preserved and blocks writes`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save(room, listOf(message(1))))
        val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
        val manifest = File(roomDir, "manifest.enc")
        val future = cipher.encrypt(
            """{"v":99,"r":"$room","n":1,"e":[]}""".toByteArray(Charsets.UTF_8),
        )
        manifest.writeBytes(future)

        val reopened = store(root, cipher)
        assertEquals(HistoryLoad.Unsupported(99), reopened.openRoom(room, 10))
        assertFalse(reopened.upsertMessages(room, listOf(message(2))))
        assertFalse(reopened.deleteMessages(room, setOf("m1")))
        assertTrue(future.contentEquals(manifest.readBytes()))
        assertEquals(HistoryLoad.Unsupported(99), reopened.loadOutcome(room))
    }

    @Test
    fun `failed replacement keeps previous manifest and data`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = store(root, cipher)
        val original = (0 until 5).map { message(it) }
        assertTrue(store.save(room, original))

        cipher.failOnEncryptNumber = cipher.encryptCalls + 1
        assertFalse(store.save(room, (10 until 20).map { message(it) }))
        cipher.failOnEncryptNumber = null

        val reopened = store(root, cipher)
        assertEquals(original, reopened.load(room))
    }

    @Test
    fun `legacy migration failure preserves source and retry succeeds`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        val messages = listOf(message(0), message(1, isMine = true, status = MessageStatus.Sent), message(2))
        val legacyJson = json.encodeToString(
            StoredHistory(roomId = room, messages = messages, schemaVersion = CURRENT_HISTORY_SCHEMA),
        )
        val perRoom = File(root, "history-${digest(room)}.enc")
        root.mkdirs()
        perRoom.writeBytes(cipher.encrypt(legacyJson.toByteArray(Charsets.UTF_8)))

        var failDirectoryRename = true
        val rename: (File, File) -> Boolean = { from, to ->
            if (failDirectoryRename && from.name.contains(".staging-")) {
                false
            } else {
                AtomicFileWriter.atomicReplace(from, to)
            }
        }
        val first = EncryptedMessageStore(
            file = legacyFile,
            cipher = cipher,
            rename = rename,
            roomDirectory = root,
        )
        val fallback = first.openRoom(room, 2) as HistoryLoad.Loaded
        assertTrue("failed migration remains visibly pending", fallback.migrationPending)
        assertEquals(messages.takeLast(2), fallback.messages)
        assertEquals(3, fallback.totalCount)
        assertFalse("legacy tail has no cursor for older pages", fallback.hasOlder)
        assertTrue("failed migration must keep source", perRoom.exists())
        assertFalse(root.listFiles().orEmpty().any { it.name.contains(".staging-") })
        // Mutations must not report success against the un-migrated legacy source.
        val firstId = messages.first().id
        assertFalse(first.deleteMessages(room, setOf(firstId)))
        assertFalse(first.markRead(room, setOf(firstId)))
        assertNull(first.unreadCount(room))

        failDirectoryRename = false
        val second = EncryptedMessageStore(
            file = legacyFile,
            cipher = cipher,
            rename = rename,
            roomDirectory = root,
        )
        val migrated = second.openRoom(room, 2) as HistoryLoad.Loaded
        assertFalse(migrated.migrationPending)
        assertEquals(messages.takeLast(2), migrated.messages)
        assertTrue(migrated.hasOlder)
        assertFalse("successful migration removes old source", perRoom.exists())
        assertEquals(messages, second.loadOutcome(room).let { (it as HistoryLoad.Loaded).messages })
    }

    @Test
    fun `legacy single-file migration respects room and future schema`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val cipher = TestCipher()
        val room = "room-a"
        val messages = listOf(message(1), message(2, isMine = true, status = MessageStatus.Sent))
        legacyFile.writeBytes(
            cipher.encrypt(
                json.encodeToString(StoredHistory(roomId = room, messages = messages)).toByteArray(Charsets.UTF_8),
            ),
        )
        val store = EncryptedMessageStore(
            file = legacyFile,
            cipher = cipher,
            roomDirectory = root,
        )
        assertEquals(HistoryLoad.Empty, store.openRoom("room-b", 10))
        assertTrue(legacyFile.exists())
        val loaded = store.openRoom(room, 10) as HistoryLoad.Loaded
        assertEquals(messages, loaded.messages)
        assertFalse(legacyFile.exists())

        val futureRoom = "future-room"
        val futureFile = File(root, "history-${digest(futureRoom)}.enc")
        val futureBytes = cipher.encrypt(
            json.encodeToString(
                StoredHistory(roomId = futureRoom, messages = listOf(message(9)), schemaVersion = 77),
            ).toByteArray(Charsets.UTF_8),
        )
        futureFile.writeBytes(futureBytes)
        val futureStore = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        assertEquals(HistoryLoad.Unsupported(77), futureStore.openRoom(futureRoom, 10))
        assertTrue(futureBytes.contentEquals(futureFile.readBytes()))
        assertFalse(futureStore.upsertMessages(futureRoom, listOf(message(10))))
        assertTrue(futureBytes.contentEquals(futureFile.readBytes()))
    }

    @Test
    fun `quarantined manifest blocks writes until explicit clear`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val cipher = TestCipher()
        val room = "room-a"
        val store = store(root, cipher, legacyFile)
        assertTrue(store.save(room, listOf(message(0), message(1))))
        val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
        val manifest = File(roomDir, "manifest.enc")
        val backup = File(roomDir, "manifest.enc.bak")
        val oldChunks = roomDir.listFiles().orEmpty().filter { it.name.startsWith("chunk-") }.map { it.name }.toSet()
        assertTrue("old chunks exist", oldChunks.isNotEmpty())
        assertTrue(manifest.renameTo(backup))

        val reopened = store(root, cipher, legacyFile)
        assertEquals(HistoryLoad.Error, reopened.openRoom(room, 10))
        assertFalse(reopened.save(room, listOf(message(9))))
        assertFalse(reopened.upsertMessages(room, listOf(message(8))))
        assertFalse(reopened.deleteMessages(room, setOf("m0")))
        assertFalse(reopened.markAllRead(room))
        assertFalse("blocked write must not create a new manifest", manifest.exists())
        assertTrue("quarantined backup stays", backup.exists())
        assertTrue(
            "old chunks stay until explicit clear",
            oldChunks.all { File(roomDir, it).exists() },
        )

        assertTrue(reopened.clear())
        assertFalse(roomDir.exists())
    }

    @Test
    fun `staging failure with unbound legacy history returns empty and preserves source`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val cipher = TestCipher()
        val room = "room-a"
        val unbound = """
            {"messages":[{"id":"orphan","text":"no room","sentAtMillis":1000,
            "isMine":false,"status":"Delivered","senderId":"peer"}],"schemaVersion":1}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val source = cipher.encrypt(unbound)
        legacyFile.writeBytes(source)
        cipher.failOnEncryptNumber = cipher.encryptCalls + 1
        val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        assertEquals("staging failure fallback must not adopt unbound history", HistoryLoad.Empty, store.openRoom(room, 10))
        cipher.failOnEncryptNumber = null
        assertTrue("unbound source must remain untouched", source.contentEquals(legacyFile.readBytes()))
        assertTrue("staging must be cleaned", root.listFiles().orEmpty().none { it.name.contains(".staging-") })
        assertTrue("no pending record may be created", store.loadPendingChanges(room)?.messages.orEmpty().isEmpty())
        assertTrue(store.load(room).isEmpty())

        val arrayBytes = """[{"id":"old","text":"no room","sentAtMillis":1,"isMine":false,"status":"Delivered"}]"""
            .toByteArray(Charsets.UTF_8)
        val arraySource = cipher.encrypt(arrayBytes)
        legacyFile.writeBytes(arraySource)
        val arrayStore = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        assertEquals(HistoryLoad.Empty, arrayStore.openRoom(room, 10))
        assertTrue("2.3.1 array must remain untouched", arraySource.contentEquals(legacyFile.readBytes()))
        assertTrue(store.load(room).isEmpty())
    }

    @Test
    fun `photo attachment updates stay outside bounded chunks`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        val room = "room-a"
        val headers = (0 until 48).map { index ->
            message(index).copy(imageBase64 = null, text = "photo header $index")
        }
        assertTrue(store.save(room, headers))
        val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
        val chunkBefore = File(roomDir, "chunk-${chunkId(store, roomDir)}.enc").length()
        val completed = headers.mapIndexed { index, header ->
            header.copy(imageBase64 = "photo-$index-" + "x".repeat(4_000))
        }
        for (message in completed) assertTrue(store.upsertMessages(room, listOf(message)))
        val chunks = roomDir.listFiles().orEmpty().filter { it.name.startsWith("chunk-") }
        assertTrue(chunks.isNotEmpty())
        val maxChunk = chunks.maxOf { it.length() }
        assertTrue("attachments must not enlarge chunks (before=$chunkBefore, max=$maxChunk)", maxChunk <= chunkBefore * 2)
        assertEquals(completed, store.load(room))
    }

    private fun chunkId(store: EncryptedMessageStore, roomDir: File): String {
        val manifest = store.openRoom("room-a", 1)
        // Single-header chunk file index from the decoded manifest entry name is not exposed;
        // derive the only chunk id from the manifest file via the store's first page.
        assertEquals(48, (manifest as HistoryLoad.Loaded).totalCount)
        return roomDir.listFiles()!!.first { it.name.startsWith("chunk-") && it.name.endsWith(".enc") }
            .name.removePrefix("chunk-").removeSuffix(".enc")
    }

    @Test
    fun `clear removes bounded rooms pending files and attachments`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val cipher = TestCipher()
        val store = store(root, cipher, legacyFile)
        assertTrue(store.save("room-a", listOf(message(0))))
        assertTrue(store.save("room-b", listOf(message(1))))
        assertTrue(store.savePending("room-a", listOf(message(2))))
        assertTrue(root.walkTopDown().any { it.name.startsWith("att-") })
        assertTrue(store.clear())
        assertEquals(
            setOf(
                "discarded-${digest("room-a")}-${digest("m0")}.enc",
                "discarded-${digest("room-a")}-${digest("m2")}.enc",
                "discarded-${digest("room-b")}-${digest("m1")}.enc",
            ),
            root.walkTopDown().filter(File::isFile).map(File::getName).toSet(),
        )
    }

    @Test
    fun `DATA-01 DATA-02 clear succeeds for missing and empty directories`() {
        val root = File(folder.root, "chat-history")
        val store = store(root, TestCipher())

        assertTrue("missing directory is already clear", store.clear())
        assertTrue(root.mkdirs())
        assertTrue("empty directory is already clear", store.clear())
        assertTrue("repeated clear is safe", store.clear())
    }

    @Test
    fun `DATA-03 unreadable root is a failure and keeps history`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher, listFiles = { dir -> if (dir == root) null else dir.listFiles() })
        assertTrue(store.save("room-a", listOf(message(0))))

        assertFalse("an unreadable directory must not report success", store.clear())
        assertTrue(root.walkTopDown().any { it.isFile })
    }

    @Test
    fun `DATA-04 unreadable nested directory is a failure`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val roomDir = File(root, "room-${digest("room-a")}")
        val store = store(root, cipher, listFiles = { dir -> if (dir == roomDir) null else dir.listFiles() })
        assertTrue(store.save("room-a", listOf(message(0))))

        assertFalse(store.clear())
        assertTrue("the room must survive an unreadable nested directory", File(roomDir, "manifest.enc").exists())
    }

    @Test
    fun `DATA-05 partial enumeration does not report success`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val roomDir = File(root, "room-${digest("room-a")}")
        val store = store(root, cipher, listFiles = { dir -> if (dir == roomDir) emptyArray() else dir.listFiles() })
        assertTrue(store.save("room-a", listOf(message(0))))

        assertFalse("a non-empty directory must not be reported as deleted", store.clear())
        assertTrue(File(roomDir, "manifest.enc").exists())
    }

    @Test
    fun `DATA-06 pending files survive a failed clear`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-a", listOf(message(0))))
        assertTrue(store.savePending("room-a", listOf(message(1))))
        val failing = store(root, cipher, listFiles = { dir -> if (dir == root) null else dir.listFiles() })

        assertFalse(failing.clear())
        assertTrue(root.walkTopDown().any { it.name.endsWith(".pending.enc") })
    }

    @Test
    fun `DATA-07 attachment deletion failure is a failure`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-a", listOf(message(0))))
        val attachments = root.walkTopDown().single { it.isDirectory && it.name == "attachments" }
        val failing = store(root, cipher, listFiles = { dir -> if (dir == attachments) null else dir.listFiles() })

        assertFalse(failing.clear())
        assertTrue(attachments.listFiles().orEmpty().isNotEmpty())
    }

    @Test
    fun `DATA-08 retry after the IO error completes the clear`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        var failing = true
        val store = store(
            root,
            cipher,
            listFiles = { dir -> if (failing && dir == root) null else dir.listFiles() },
        )
        assertTrue(store.save("room-a", listOf(message(0))))
        assertFalse(store.clear())

        failing = false
        assertTrue(store.clear())
        assertEquals(
            listOf("discarded-${digest("room-a")}-${digest("m0")}.enc"),
            root.walkTopDown().filter(File::isFile).map(File::getName).toList(),
        )
    }

    @Test
    fun `clear remembers message ids from unopened legacy history and pending records`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val cipher = TestCipher()
        val store = store(root, cipher, legacyFile)
        legacyFile.writeBytes(cipher.encrypt(encodeHistory("legacy-room", listOf(message(1)))))
        assertTrue(store.savePending("pending-room", listOf(message(2))))

        assertTrue(store.clear())

        val reopened = store(root, cipher, legacyFile)
        assertEquals(true, reopened.wasDiscarded("legacy-room", "m1"))
        assertEquals(true, reopened.wasDiscarded("pending-room", "m2"))
        assertEquals(false, reopened.wasDiscarded("pending-room", "m1"))
        assertTrue(reopened.load("legacy-room").isEmpty())
        assertTrue(reopened.loadPending("pending-room").orEmpty().isEmpty())
    }

    @Test
    fun `DATA-10 cleared history does not come back after reopen`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-a", listOf(message(0))))
        assertTrue(store.clear())

        val reopened = store(root, cipher)
        assertEquals(HistoryLoad.Empty, reopened.openRoom("room-a", 10))
        assertTrue(reopened.load("room-a").isEmpty())
    }

    @Test
    fun `DATA-11 messages accepted after clearing an active room are saved`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-a", listOf(message(0))))
        assertTrue(store.clear())

        assertTrue(store.save("room-a", listOf(message(5))))
        assertEquals(listOf(message(5)), store.load("room-a"))
    }

    @Test
    fun `DATA-12 unknown neighbouring files are untouched`() {
        val root = File(folder.root, "chat-history")
        val store = store(root, TestCipher())
        assertTrue(root.mkdirs())
        val unknown = File(root, "notes.txt")
        unknown.writeText("keep me")

        assertTrue(store.clear())
        assertEquals("keep me", unknown.readText())
    }

    @Test
    fun `clear removes staging sidecars chunks and attachments`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-a", listOf(message(0))))
        val roomDir = File(root, "room-${digest("room-a")}")
        File(roomDir, "chunk-dead.enc.tmp").writeText("tmp")
        File(roomDir, "manifest.enc.bak").writeText("bak")
        val staging = File(root, "room-${digest("room-a")}.staging-00000000-0000-4000-8000-000000000000")
        assertTrue(staging.mkdirs())
        File(staging, "manifest.enc").writeText("staged")

        assertTrue(store.clear())
        assertEquals(
            listOf("discarded-${digest("room-a")}-${digest("m0")}.enc"),
            root.walkTopDown().filter(File::isFile).map(File::getName).toList(),
        )
    }

    @Test
    fun `STAGE-01 STAGE-02 STAGE-08 interrupted staging is cleaned and migration retries`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        val messages = listOf(
            message(0),
            message(1, isMine = true, status = MessageStatus.Sent),
            message(10),
        )
        root.mkdirs()
        File(root, "history-${digest(room)}.enc").writeBytes(
            cipher.encrypt(json.encodeToString(StoredHistory(roomId = room, messages = messages)).toByteArray()),
        )
        val first = staging(root, room, "00000000-0000-4000-8000-000000000001")
        val second = staging(root, room, "00000000-0000-4000-8000-000000000002")
        val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)

        val loaded = store.openRoom(room, 10) as HistoryLoad.Loaded

        assertEquals(messages, loaded.messages)
        assertFalse("all stale staging directories are removed", first.exists() || second.exists())
    }

    @Test
    fun `STAGE-03 committed room survives staging cleanup`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val room = "room-a"
        val store = store(root, cipher)
        assertTrue(store.save(room, listOf(message(0))))
        val orphan = staging(root, room, "00000000-0000-4000-8000-000000000003")

        val loaded = store(root, cipher).openRoom(room, 10) as HistoryLoad.Loaded

        assertEquals(listOf(message(0)), loaded.messages)
        assertFalse(orphan.exists())
    }

    @Test
    fun `STAGE-04 STAGE-07 cleanup failure keeps the legacy source`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        val messages = listOf(message(0), message(1))
        root.mkdirs()
        val source = File(root, "history-${digest(room)}.enc")
        source.writeBytes(
            cipher.encrypt(json.encodeToString(StoredHistory(roomId = room, messages = messages)).toByteArray()),
        )
        val orphan = staging(root, room, "00000000-0000-4000-8000-000000000004")
        val rename: (File, File) -> Boolean = { from, to ->
            if (from.name.contains(".staging-")) false else AtomicFileWriter.atomicReplace(from, to)
        }
        val store = EncryptedMessageStore(
            file = legacyFile,
            cipher = cipher,
            rename = rename,
            roomDirectory = root,
            listFiles = { dir -> if (dir == orphan) null else dir.listFiles() },
        )

        val fallback = store.openRoom(room, 2) as HistoryLoad.Loaded

        assertTrue(fallback.migrationPending)
        assertTrue("cleanup failure must not remove the source", source.exists())
        assertTrue("an undeletable orphan stays visible", orphan.exists())

        val retry = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        val migrated = retry.openRoom(room, 10) as HistoryLoad.Loaded
        assertFalse(migrated.migrationPending)
        assertFalse("the retry removes the stale staging", orphan.exists())
        assertFalse("the committed migration removes the source", source.exists())
    }

    @Test
    fun `STAGE-05 an active migration staging is not cleaned`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        root.mkdirs()
        File(root, "history-${digest(room)}.enc").writeBytes(
            cipher.encrypt(
                json.encodeToString(StoredHistory(roomId = room, messages = listOf(message(0)))).toByteArray(),
            ),
        )
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val decrypts = java.util.concurrent.atomic.AtomicInteger()
        cipher.onDecrypt = {
            // Первый decrypt — проверка заголовка до создания staging.
            if (decrypts.incrementAndGet() >= 2) {
                started.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val first = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        val migration = FutureTask { first.openRoom(room, 10) }
        val worker = Thread(migration)
        worker.start()
        try {
            assertTrue("migration did not reach decrypt", started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val active = root.listFiles().orEmpty().single { it.name.contains(".staging-") }
            val second = EncryptedMessageStore(file = legacyFile, cipher = TestCipher(), roomDirectory = root)

            second.openRoom("room-b", 10)

            assertTrue("active migration staging must survive another store's cleanup", active.exists())
        } finally {
            release.countDown()
            worker.join(10_000)
        }
        val result = migration.get(1, java.util.concurrent.TimeUnit.SECONDS) as HistoryLoad.Loaded
        assertEquals(listOf(message(0)), result.messages)
    }

    @Test
    fun `STAGE-06 unknown directories are preserved`() {
        val root = File(folder.root, "chat-history")
        root.mkdirs()
        val unknown = File(root, "keep-me")
        assertTrue(unknown.mkdirs())
        File(unknown, "data.bin").writeText("keep")
        val store = store(root, TestCipher())

        store.openRoom("room-a", 10)

        assertEquals("keep", File(unknown, "data.bin").readText())
    }

    @Test
    fun `STAGE-10 cleanup does not follow a symlink outside the root`() {
        val root = File(folder.root, "chat-history")
        val outside = File(folder.root, "outside")
        assertTrue(outside.mkdirs())
        val keep = File(outside, "keep.txt").apply { writeText("keep") }
        root.mkdirs()
        val orphan = staging(root, "room-a", "00000000-0000-4000-8000-000000000005")
        try {
            java.nio.file.Files.createSymbolicLink(File(orphan, "link").toPath(), outside.toPath())
        } catch (error: Exception) {
            org.junit.Assume.assumeTrue("symlinks unavailable: $error", false)
        }
        val store = store(root, TestCipher())

        store.openRoom("room-a", 10)

        assertFalse(orphan.exists())
        assertEquals("keep", keep.readText())
    }

    @Test
    fun `STAGE-11 staging is registered before cleanup can see it`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        val messages = listOf(message(0), message(1))
        root.mkdirs()
        File(root, "history-${digest(room)}.enc").writeBytes(
            cipher.encrypt(json.encodeToString(StoredHistory(roomId = room, messages = messages)).toByteArray()),
        )
        var created: File? = null
        var survivedCleanup = false
        val store = EncryptedMessageStore(
            file = legacyFile,
            cipher = cipher,
            roomDirectory = root,
            onStagingCreated = { staging ->
                created = staging
                // Ровно та точка, где раньше каталог уже существовал,
                // но ещё не был зарегистрирован как активный.
                EncryptedMessageStore(file = legacyFile, cipher = TestCipher(), roomDirectory = root)
                    .openRoom("room-other", 10)
                survivedCleanup = staging.exists()
            },
        )

        val loaded = store.openRoom(room, 10) as HistoryLoad.Loaded

        assertEquals(messages, loaded.messages)
        assertTrue("cleanup deleted a staging directory that was already visible", survivedCleanup)
        assertFalse("committed staging must be gone", created!!.exists())
    }

    @Test
    fun `STAGE-12 concurrent migrations keep each others staging`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val rooms = listOf("room-a", "room-b")
        val cipher = TestCipher()
        root.mkdirs()
        for (room in rooms) {
            File(root, "history-${digest(room)}.enc").writeBytes(
                cipher.encrypt(
                    json.encodeToString(StoredHistory(roomId = room, messages = listOf(message(0)))).toByteArray(),
                ),
            )
        }
        val ready = java.util.concurrent.CountDownLatch(rooms.size)
        val release = java.util.concurrent.CountDownLatch(1)
        val hook: (File) -> Unit = {
            ready.countDown()
            ready.await(10, java.util.concurrent.TimeUnit.SECONDS)
            release.await(10, java.util.concurrent.TimeUnit.SECONDS)
        }
        val results = java.util.concurrent.ConcurrentHashMap<String, HistoryLoad>()
        val workers = rooms.map { room ->
            val store = EncryptedMessageStore(
                file = legacyFile,
                cipher = cipher,
                roomDirectory = root,
                onStagingCreated = hook,
            )
            Thread { results[room] = store.openRoom(room, 10) }
        }
        workers.forEach(Thread::start)
        try {
            assertTrue("migrations did not reach staging", ready.await(10, java.util.concurrent.TimeUnit.SECONDS))
            val staging = root.listFiles().orEmpty().filter { it.name.contains(".staging-") }
            assertEquals(2, staging.size)
            // Уборка третьего экземпляра не имеет права тронуть ни один активный staging.
            EncryptedMessageStore(file = legacyFile, cipher = TestCipher(), roomDirectory = root)
                .openRoom("room-other", 10)
            assertTrue(
                "concurrent cleanup removed an active staging directory",
                staging.all { it.exists() },
            )
        } finally {
            release.countDown()
            workers.forEach { it.join(10_000) }
        }
        for (room in rooms) {
            assertEquals(listOf(message(0)), (results[room] as HistoryLoad.Loaded).messages)
        }
    }

    @Test
    fun `STAGE-13 non-canonical staging suffix is preserved`() {
        val root = File(folder.root, "chat-history")
        root.mkdirs()
        val unknown = File(root, "room-${digest("room-a")}.staging-not-a-uuid")
        assertTrue(unknown.mkdirs())
        File(unknown, "data.bin").writeText("keep")

        store(root, TestCipher()).openRoom("room-a", 10)

        assertEquals("keep", File(unknown, "data.bin").readText())
    }

    @Test
    fun `corrupted sharded manifest with bad tag recovers from tmp`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = store(root, cipher)
        val messages = (0 until 3).map { message(it) }
        assertTrue(store.save(room, messages))
        val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
        val manifest = File(roomDir, "manifest.enc")
        val good = manifest.readBytes()
        val tmp = File(roomDir, "manifest.enc.tmp")
        tmp.writeBytes(good)
        manifest.writeBytes(byteArrayOf(1, 2, 3, 4))

        val reopened = store(root, cipher)
        val loaded = reopened.openRoom(room, 10) as HistoryLoad.Loaded

        assertEquals(messages, loaded.messages)
        assertFalse("tmp must be promoted to primary", tmp.exists())
        assertFalse("recovered manifest must not be quarantined", File(roomDir, "manifest.enc.bak").exists())
        assertTrue(good.contentEquals(manifest.readBytes()))
    }

    @Test
    fun `corrupted sharded manifest with bad tag is quarantined to bak`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save(room, listOf(message(1))))
        val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
        val manifest = File(roomDir, "manifest.enc")
        val corrupt = byteArrayOf(1, 2, 3, 4)
        manifest.writeBytes(corrupt)

        val reopened = store(root, cipher)

        assertEquals(HistoryLoad.Error, reopened.openRoom(room, 10))
        val backup = File(roomDir, "manifest.enc.bak")
        assertTrue("corrupt manifest must be moved to quarantine", backup.exists())
        assertTrue(corrupt.contentEquals(backup.readBytes()))
        assertFalse(manifest.exists())
        assertFalse("quarantined room must reject writes", reopened.upsertMessages(room, listOf(message(5))))
    }

    @Test
    fun `failed manifest root write removes newly written index shards`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save(room, listOf(message(1))))
        val roomDir = root.listFiles()!!.single { it.isDirectory && it.name.startsWith("room-") }
        fun shards(): List<File> = roomDir.listFiles().orEmpty()
            .filter { it.name.startsWith("index-") && it.name.endsWith(".enc") }
        assertEquals(1, shards().size)
        val oldShard = shards().single()

        // Next encryption calls: chunk write, new index shard write, root write.
        cipher.failOnEncryptNumber = cipher.encryptCalls + 3
        assertFalse(store.upsertMessages(room, listOf(message(2))))
        cipher.failOnEncryptNumber = null

        assertEquals("new shard must not stay orphaned", listOf(oldShard.name), shards().map { it.name })
        val reopened = store(root, cipher)
        assertEquals(listOf(message(1)), reopened.openRoom(room, 10).let { (it as HistoryLoad.Loaded).messages })
    }

    @Test
    fun `committed migration cleans leftover legacy source on next open`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        val messages = listOf(message(1), message(2))
        root.mkdirs()
        val perRoom = File(root, "history-${digest(room)}.enc")
        val sourceBytes = cipher.encrypt(
            json.encodeToString(StoredHistory(roomId = room, messages = messages)).toByteArray(Charsets.UTF_8),
        )
        perRoom.writeBytes(sourceBytes)
        val first = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        assertEquals(messages, (first.openRoom(room, 10) as HistoryLoad.Loaded).messages)
        assertFalse(perRoom.exists())

        // Simulate a crash after the directory rename but before clearLegacySource.
        perRoom.writeBytes(sourceBytes)
        // An unrelated legacy file for another room must survive opening room-a.
        legacyFile.writeBytes(
            cipher.encrypt(
                json.encodeToString(StoredHistory(roomId = "room-b", messages = listOf(message(3)))).toByteArray(),
            ),
        )
        val second = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)
        assertEquals(messages, (second.openRoom(room, 10) as HistoryLoad.Loaded).messages)

        assertFalse("leftover source of the committed room must be removed", perRoom.exists())
        assertTrue("legacy source of another room must be preserved", legacyFile.exists())
    }

    @Test
    fun `staging cleanup is retried on the same store after a failed deletion`() {
        val root = File(folder.root, "chat-history")
        val room = "room-a"
        root.mkdirs()
        val orphan = staging(root, room, "00000000-0000-4000-8000-000000000010")
        var failOrphan = true
        val store = EncryptedMessageStore(
            file = File(folder.root, "history.enc"),
            cipher = TestCipher(),
            roomDirectory = root,
            listFiles = { dir -> if (failOrphan && dir == orphan) null else dir.listFiles() },
        )

        store.openRoom(room, 10)
        assertTrue("failed deletion leaves staging for retry", orphan.exists())

        failOrphan = false
        store.openRoom(room, 10)
        assertFalse("same store instance must retry cleanup", orphan.exists())
    }

    @Test
    fun `mutations fail closed while matching legacy source awaits migration`() {
        val root = File(folder.root, "chat-history")
        val legacyFile = File(folder.root, "history.enc")
        val room = "room-a"
        val cipher = TestCipher()
        root.mkdirs()
        val perRoom = File(root, "history-${digest(room)}.enc")
        perRoom.writeBytes(
            cipher.encrypt(
                json.encodeToString(StoredHistory(roomId = room, messages = listOf(message(1)))).toByteArray(),
            ),
        )
        val store = EncryptedMessageStore(file = legacyFile, cipher = cipher, roomDirectory = root)

        assertFalse(store.deleteMessages(room, setOf("m1")))
        assertFalse(store.markAllRead(room))
        assertFalse(store.markRead(room, setOf("m1")))
        assertNull(store.unreadCount(room))
        assertFalse(store.upsertMessages(room, listOf(message(2))))
        assertFalse(store.save(room, listOf(message(2))))
        assertTrue("legacy source must stay authoritative", perRoom.exists())
    }

    @Test
    fun `manifest copied from another room directory is rejected`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-a", listOf(message(1))))
        val dirA = File(root, "room-${digest("room-a")}")
        val dirB = File(root, "room-${digest("room-b")}")
        assertTrue(dirA.copyRecursively(dirB))

        val reopened = store(root, cipher)

        assertEquals(HistoryLoad.Error, reopened.openRoom("room-b", 10))
        assertTrue(File(dirB, "manifest.enc.bak").exists())
        assertFalse(File(dirB, "manifest.enc").exists())
    }

    @Test
    fun `chunk from another room is rejected`() {
        val root = File(folder.root, "chat-history")
        val cipher = TestCipher()
        val store = store(root, cipher)
        assertTrue(store.save("room-b", listOf(message(1))))
        val dirB = File(root, "room-${digest("room-b")}")
        val chunkFile = dirB.listFiles().orEmpty().single { it.name.startsWith("chunk-") && it.name.endsWith(".enc") }
        val chunk = json.decodeFromString<StoredChunk>(
            cipher.decrypt(chunkFile.readBytes()).toString(Charsets.UTF_8),
        )
        chunkFile.writeBytes(
            cipher.encrypt(
                json.encodeToString(chunk.copy(roomId = "room-a")).toByteArray(Charsets.UTF_8),
            ),
        )

        val reopened = store(root, cipher)

        assertEquals(HistoryLoad.Error, reopened.openRoom("room-b", 10))
        assertNull(reopened.findById("room-b", "m1"))
    }

    private fun staging(root: File, room: String, suffix: String): File {
        val directory = File(root, "room-${digest(room)}.staging-$suffix")
        assertTrue(directory.mkdirs())
        File(directory, "manifest.enc").writeText("partial migration")
        return directory
    }

    private fun store(
        root: File,
        cipher: TestCipher,
        legacyFile: File = File(folder.root, "history.enc"),
        listFiles: (File) -> Array<File>? = { directory -> directory.listFiles() },
    ): EncryptedMessageStore = EncryptedMessageStore(
        file = legacyFile,
        cipher = cipher,
        roomDirectory = root,
        listFiles = listFiles,
    )

    private fun message(
        index: Int,
        isMine: Boolean = index % 3 == 0,
        status: MessageStatus = if (isMine) MessageStatus.Read else MessageStatus.Delivered,
        sentAt: Long = 1_000L,
    ) = ChatMessage(
        id = "m$index",
        text = "message $index",
        sentAtMillis = sentAt,
        isMine = isMine,
        status = status,
        imageBase64 = if (index % 10 == 0) "photo-$index" else null,
        senderId = if (isMine) "me" else "peer",
        senderName = if (isMine) "Me" else "Peer",
    )

    private fun ChatMessage.isUnread(): Boolean = !isMine && !isSystem && status != MessageStatus.Read

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private class TestCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var encryptCalls = 0
        var failOnEncryptNumber: Int? = null

        @Volatile
        var onDecrypt: (() -> Unit)? = null

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            if (failOnEncryptNumber == encryptCalls) throw IllegalStateException("injected encrypt failure")
            return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }

        override fun decrypt(bytes: ByteArray): ByteArray {
            onDecrypt?.invoke()
            if (bytes.isEmpty() || bytes[0] != key) throw AEADBadTagException("bad ciphertext")
            return bytes.copyOfRange(1, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun resetKey() = Unit
    }
}
