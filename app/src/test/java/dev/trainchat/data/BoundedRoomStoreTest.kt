package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.File
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertTrue("failed migration must keep source", perRoom.exists())
        assertFalse(root.listFiles().orEmpty().any { it.name.contains(".staging-") })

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
        assertFalse(root.exists() && root.walkTopDown().any { it.isFile })
    }

    private fun store(
        root: File,
        cipher: TestCipher,
        legacyFile: File = File(folder.root, "history.enc"),
    ): EncryptedMessageStore = EncryptedMessageStore(
        file = legacyFile,
        cipher = cipher,
        roomDirectory = root,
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
