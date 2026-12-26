package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BoundedRoomStoreBranchCoverageTest {
    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun tearDown() {
        RoomStoreDiagnostics.reset()
    }

    private val json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    private val legacyFile get() = File(folder.root, "history.enc")
    private val root get() = File(folder.root, "chat-history")

    private fun roomDir(room: String): File = File(root, "room-${digest(room)}")

    private fun digest(value: String): String = digest(value.toByteArray(Charsets.UTF_8))

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class TestCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var encryptCalls = 0
        var failManifestEncryptWith: Throwable? = null

        override fun encryptArtifact(path: String, plain: ByteArray): ByteArray {
            if (path.endsWith("/manifest.enc")) failManifestEncryptWith?.let { throw it }
            return encrypt(plain)
        }

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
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

    private fun store(cipher: TestCipher = TestCipher()) = EncryptedMessageStore(
        file = legacyFile,
        cipher = cipher,
        roomDirectory = root,
    )

    private fun bounded(
        cipher: TestCipher = TestCipher(),
        renameDirectory: (File, File) -> Boolean = { from, to ->
            try {
                java.nio.file.Files.move(from.toPath(), to.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                true
            } catch (_: Exception) {
                false
            }
        },
        listFiles: (File) -> Array<File>? = { it.listFiles() },
        onStagingCreated: (File) -> Unit = {},
    ) = BoundedRoomStore(
        root = root,
        legacyFile = legacyFile,
        cipher = cipher,
        legacyWriter = AtomicFileWriter(),
        renameDirectory = renameDirectory,
        listFiles = listFiles,
        onStagingCreated = onStagingCreated,
    )

    private fun message(
        index: Int,
        isMine: Boolean = index % 3 == 0,
        status: MessageStatus = if (isMine) MessageStatus.Read else MessageStatus.Delivered,
        sentAt: Long = 1_000L,
        senderId: String? = if (isMine) "me" else "peer",
        isSystem: Boolean = false,
        imagePending: Boolean = false,
        imageBase64: String? = null,
        text: String = "message $index",
    ) = ChatMessage(
        id = "m$index",
        text = text,
        sentAtMillis = sentAt,
        isMine = isMine,
        status = status,
        imageBase64 = imageBase64,
        senderId = senderId,
        isSystem = isSystem,
        imagePending = imagePending,
    )

    private fun writeLegacy(room: String, messages: List<ChatMessage>, cipher: TestCipher, file: File = legacyFile) {
        val text = json.encodeToString(StoredHistory(roomId = room, messages = messages))
        file.parentFile?.mkdirs()
        file.writeBytes(cipher.encrypt(text.toByteArray(Charsets.UTF_8)))
    }

    private fun writePlain(file: File, text: String, cipher: TestCipher) {
        file.writeBytes(cipher.encrypt(text.toByteArray(Charsets.UTF_8)))
    }

    private fun readPlain(file: File, cipher: TestCipher): String = cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8)

    private fun rootManifest(room: String, cipher: TestCipher): RoomManifest {
        val plain = readPlain(File(roomDir(room), "manifest.enc"), cipher)
        return json.decodeFromString(plain)
    }

    private fun writeRootManifest(room: String, cipher: TestCipher, manifest: RoomManifest) {
        writePlain(File(roomDir(room), "manifest.enc"), json.encodeToString(manifest), cipher)
    }

    private fun entries(room: String, cipher: TestCipher): List<IndexEntry> {
        val root = rootManifest(room, cipher)
        return root.indexShards.sortedBy { it.bucket }.flatMap { ref ->
            json.decodeFromString<StoredIndexShard>(
                readPlain(File(roomDir(room), "index-${ref.id}.enc"), cipher),
            ).entries
        }
    }

    private fun legacyManifest(
        room: String,
        entries: List<IndexEntry>,
        nextSequence: Long = entries.size.toLong(),
    ) = RoomManifest(schemaVersion = 2, roomId = room, nextSequence = nextSequence, entries = entries)

    private fun entry(
        id: String,
        seq: Long,
        chunkId: String,
        mine: Boolean = false,
        unread: Boolean = false,
        read: Boolean = false,
        senderId: String? = "peer",
        pendingImage: Boolean = false,
    ) = IndexEntry(
        id = id,
        seq = seq,
        chunkId = chunkId,
        unread = unread,
        mine = mine,
        read = read,
        senderId = senderId,
        pendingImage = pendingImage,
    )

    private fun chunkFiles(room: String): List<File> {
        val files = roomDir(room).listFiles().orEmpty()
        return files.filter { it.name.startsWith("chunk-") && it.name.endsWith(".enc") }
    }

    @Test
    fun `unknown room returns empty from openLatest loadAll and loadOlder without creating storage`() {
        val direct = bounded()

        assertEquals(HistoryLoad.Empty, direct.openLatest("ghost", 10))
        assertEquals(HistoryLoad.Empty, direct.loadAll("ghost"))
        assertEquals(HistoryLoad.Empty, direct.loadOlder("ghost", 10L, 5))
        assertFalse(root.exists())
    }

    @Test
    fun `upsertMessages with an empty list succeeds without creating a room directory`() {
        val direct = bounded()

        assertTrue(direct.upsertMessages("room-a", emptyList()))
        assertFalse(root.exists())
    }

    @Test
    fun `upsertMessages splits chunks at the message count and payload boundaries`() {
        val direct = bounded()
        val many = (0 until 49).map { message(it) }
        assertTrue(direct.upsertMessages("room-a", many))

        val loaded = direct.loadAll("room-a") as HistoryLoad.Loaded
        assertEquals(many.map { it.id }, loaded.messages.map { it.id })
        assertEquals(2, chunkFiles("room-a").size)
        assertEquals("m48", direct.findById("room-a", "m48")?.id)

        val huge = "x".repeat(600_000)
        assertTrue(
            direct.upsertMessages(
                "room-b",
                listOf(message(0, text = huge), message(1, text = huge)),
            ),
        )
        val loadedHuge = direct.loadAll("room-b") as HistoryLoad.Loaded
        assertEquals(listOf("m0", "m1"), loadedHuge.messages.map { it.id })
        assertTrue(loadedHuge.messages.all { it.text == huge })
        assertEquals(2, chunkFiles("room-b").size)
    }

    @Test
    fun `upsertMessages replacing a photo removes the stale attachment and old chunk`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "old-photo"))))
        val attachments = File(roomDir("room-a"), "attachments")
        val oldFile = attachments.listFiles().orEmpty().single()
        val oldChunk = chunkFiles("room-a").single()
        val direct = bounded(cipher)

        assertTrue(direct.upsertMessages("room-a", listOf(message(0, imageBase64 = "new-photo"))))

        val remaining = attachments.listFiles().orEmpty()
        assertEquals(1, remaining.size)
        assertFalse(oldFile.exists())
        assertEquals("new-photo", readPlain(remaining.single(), cipher))
        assertFalse(oldChunk.exists())
        assertEquals(1, chunkFiles("room-a").size)
        assertEquals("new-photo", direct.findById("room-a", "m0")?.imageBase64)
    }

    @Test
    fun `markRead reuses unchanged index shards and rewrites touched ones`() {
        val cipher = TestCipher()
        val messages = (0 until 130).map { message(it) }
        assertTrue(store(cipher).save("room-a", messages))
        val direct = bounded(cipher)
        val before = rootManifest("room-a", cipher).indexShards.associate { it.bucket to it.id }
        assertEquals(setOf(0L, 1L), before.keys)

        assertTrue(direct.markRead("room-a", setOf("m1")))

        val after = rootManifest("room-a", cipher).indexShards.associate { it.bucket to it.id }
        assertEquals("untouched shard must keep its id", before[1L], after[1L])
        assertNotEquals("rewritten shard must get a fresh id", before[0L], after[0L])
        assertEquals(MessageStatus.Read, direct.findById("room-a", "m1")?.status)
    }

    @Test
    fun `deleteMessages removing the whole chunk leaves an empty loadable room`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val oldChunk = chunkFiles("room-a").single()
        val direct = bounded(cipher)

        assertTrue(direct.deleteMessages("room-a", setOf("m0", "m1")))

        assertFalse(oldChunk.exists())
        assertFalse(direct.roomHasData("room-a"))
        assertEquals(HistoryLoad.Empty, direct.openLatest("room-a", 10))
    }

    @Test
    fun `deleteMessages failure rolls back rewritten chunks and keeps every message`() {
        val cipher = TestCipher()
        val messages = listOf(message(0), message(1), message(2))
        assertTrue(store(cipher).save("room-a", messages))
        val direct = bounded(cipher)
        val chunksBefore = chunkFiles("room-a").map { it.name }.toSet()

        cipher.failManifestEncryptWith = IOException("commit failed")
        assertFalse(direct.deleteMessages("room-a", setOf("m0")))
        cipher.failManifestEncryptWith = null

        assertEquals(chunksBefore, chunkFiles("room-a").map { it.name }.toSet())
        assertEquals(messages.map { it.id }, (direct.loadAll("room-a") as HistoryLoad.Loaded).messages.map { it.id })
    }

    @Test
    fun `partial markRead skips pending photo headers and keeps chunk mates unread`() {
        val cipher = TestCipher()
        assertTrue(
            store(cipher).save(
                "room-a",
                listOf(
                    message(0, isMine = false, status = MessageStatus.Delivered),
                    message(1, isMine = false, status = MessageStatus.Delivered),
                    message(2, isMine = false, status = MessageStatus.Delivered, imagePending = true),
                ),
            ),
        )
        val direct = bounded(cipher)

        assertTrue(direct.markRead("room-a", setOf("m0", "m2")))

        val loaded = (direct.loadAll("room-a") as HistoryLoad.Loaded).messages.associateBy { it.id }
        assertEquals(MessageStatus.Read, loaded.getValue("m0").status)
        assertEquals(MessageStatus.Delivered, loaded.getValue("m1").status)
        assertEquals(MessageStatus.Delivered, loaded.getValue("m2").status)
        assertEquals(2, direct.unreadCount("room-a"))
        assertEquals(1, direct.unreadIncompleteCount("room-a"))

        assertTrue(direct.markAllRead("room-a"))
        val afterAll = (direct.loadAll("room-a") as HistoryLoad.Loaded).messages.associateBy { it.id }
        assertEquals(MessageStatus.Read, afterAll.getValue("m1").status)
        assertEquals(MessageStatus.Delivered, afterAll.getValue("m2").status)
        assertEquals(1, direct.unreadCount("room-a"))
        assertEquals(1, direct.unreadIncompleteCount("room-a"))
    }

    @Test
    fun `markRead commit failure returns false and preserves unread status`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, isMine = false, status = MessageStatus.Delivered))))
        val direct = bounded(cipher)
        val chunksBefore = chunkFiles("room-a").map { it.name }.toSet()

        cipher.failManifestEncryptWith = IOException("commit failed")
        assertFalse(direct.markRead("room-a", setOf("m0")))
        cipher.failManifestEncryptWith = null

        assertEquals(chunksBefore, chunkFiles("room-a").map { it.name }.toSet())
        assertEquals(MessageStatus.Delivered, direct.findById("room-a", "m0")?.status)
        assertEquals(1, direct.unreadCount("room-a"))
    }

    @Test
    fun `replaceAll with an empty history clears chunks shards and attachments`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"), message(1))))
        val direct = bounded(cipher)

        assertTrue(direct.replaceAll("room-a", emptyList()))

        assertFalse(direct.roomHasData("room-a"))
        assertEquals(HistoryLoad.Empty, direct.openLatest("room-a", 10))
        assertEquals(0, chunkFiles("room-a").size)
        assertEquals(
            0,
            roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("index-") },
        )
        assertEquals(0, File(roomDir("room-a"), "attachments").listFiles().orEmpty().size)
    }

    @Test
    fun `replaceAll refuses rooms with a pending legacy migration`() {
        val cipher = TestCipher()
        val direct = bounded(cipher, renameDirectory = { _, _ -> false })
        writeLegacy("room-a", (0..4).map { message(it) }, cipher)

        val tail = direct.openLatest("room-a", 2) as HistoryLoad.Loaded
        assertTrue(tail.migrationPending)
        assertFalse(direct.replaceAll("room-a", listOf(message(9))))
        assertTrue(legacyFile.exists())
        assertFalse(direct.upsertMessages("room-a", listOf(message(9))))
    }

    @Test
    fun `importLegacy replaces an empty pre-existing room directory and clears the source`() {
        val cipher = TestCipher()
        writeLegacy("room-a", listOf(message(0, isMine = false)), cipher)
        assertTrue(roomDir("room-a").mkdirs())
        val direct = bounded(cipher)

        val loaded = direct.openLatest("room-a", 10) as HistoryLoad.Loaded

        assertEquals(listOf("m0"), loaded.messages.map { it.id })
        assertFalse(legacyFile.exists())
        assertTrue(direct.roomHasData("room-a"))
    }

    @Test
    fun `importLegacy adopts a committed manifest created during staging and removes the source`() {
        val cipher = TestCipher()
        writeLegacy("room-a", listOf(message(0, isMine = false)), cipher)
        var stagedSave = false
        val direct = bounded(
            cipher,
            onStagingCreated = {
                val raceRoot = File(folder.root, "race-root")
                val raceStore = BoundedRoomStore(
                    root = raceRoot,
                    legacyFile = File(folder.root, "race.enc"),
                    cipher = cipher,
                    legacyWriter = AtomicFileWriter(),
                )
                stagedSave = raceStore.replaceAll("room-a", listOf(message(99, isMine = false)))
                File(raceRoot, "room-${digest("room-a")}").copyRecursively(roomDir("room-a"), overwrite = true)
            },
        )

        val loaded = direct.openLatest("room-a", 10) as HistoryLoad.Loaded

        assertTrue(stagedSave)
        assertEquals(listOf("m99"), loaded.messages.map { it.id })
        assertFalse(legacyFile.exists())
        assertFalse(root.listFiles().orEmpty().any { it.name.contains(".staging-") })
    }

    @Test
    fun `unreadable legacy source blocks destructive operations and is quarantined`() {
        val cipher = TestCipher()
        legacyFile.writeBytes(byteArrayOf(1, 2, 3))
        val direct = bounded(cipher)

        assertFalse(direct.deleteMessages("room-a", setOf("m0")))
        assertFalse(direct.markRead("room-a", setOf("m0")))
        assertFalse(legacyFile.exists())
        assertTrue(File(legacyFile.parentFile, legacyFile.name + ".bak").exists())
    }

    @Test
    fun `legacy history is recovered from a pending tmp copy and removed after import`() {
        val cipher = TestCipher()
        val tmp = File(folder.root, legacyFile.name + ".tmp")
        writeLegacy("room-a", listOf(message(0, isMine = false)), cipher, file = tmp)
        val direct = bounded(cipher)

        val loaded = direct.openLatest("room-a", 10) as HistoryLoad.Loaded

        assertEquals(listOf("m0"), loaded.messages.map { it.id })
        assertFalse(legacyFile.exists())
        assertFalse(tmp.exists())
    }

    @Test
    fun `committed room quarantines an unreadable legacy source without failing the load`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, isMine = false))))
        legacyFile.writeBytes(byteArrayOf(1, 2, 3))
        val direct = bounded(cipher)

        val loaded = direct.openLatest("room-a", 10) as HistoryLoad.Loaded

        assertEquals(listOf("m0"), loaded.messages.map { it.id })
        assertFalse(legacyFile.exists())
        assertTrue(File(legacyFile.parentFile, legacyFile.name + ".bak").exists())
    }

    @Test
    fun `orphaned staging cleanup retries after a transient listing failure`() {
        val cipher = TestCipher()
        val orphan = File(root, "room-${digest("room-a")}.staging-123e4567-e89b-42d3-a456-426614174000")
        File(orphan, "attachments").mkdirs()
        var rootCalls = 0
        val direct = bounded(
            cipher,
            listFiles = { dir ->
                if (dir == root && rootCalls++ == 0) null else dir.listFiles()
            },
        )

        assertEquals(HistoryLoad.Empty, direct.openLatest("room-a", 10))
        assertTrue("cleanup must not mark itself done on listing failure", orphan.exists())

        assertEquals(HistoryLoad.Empty, direct.openLatest("room-a", 10))
        assertFalse(orphan.exists())
    }

    @Test
    fun `findReadReceiptTargets skips ineligible fast path rows across all guard branches`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, isMine = false, status = MessageStatus.Read))))
        val chunkId = entries("room-a", cipher).single().chunkId
        val rows = listOf(
            entry("valid", 0L, chunkId, read = true, senderId = "peer-valid"),
            entry("mine", 1L, chunkId, mine = true, read = true, senderId = "me"),
            entry("unread", 2L, chunkId, unread = true, read = false, senderId = "peer-u"),
            entry("pending", 3L, chunkId, read = true, senderId = "peer-p", pendingImage = true),
            entry("blank", 4L, chunkId, read = true, senderId = "   "),
        )
        writeRootManifest(
            "room-a",
            cipher,
            legacyManifest("room-a", rows, nextSequence = 5L),
        )

        assertEquals(
            listOf("valid" to "peer-valid"),
            bounded(cipher).findReadReceiptTargets("room-a"),
        )
    }

    @Test
    fun `paged reads handle exact page and single item boundaries`() {
        val cipher = TestCipher()
        val messages = (0 until 3).map { message(it, isMine = false, status = MessageStatus.Delivered) }
        assertTrue(store(cipher).save("room-a", messages))
        val direct = bounded(cipher)

        val exact = direct.openLatest("room-a", 3) as HistoryLoad.Loaded
        assertEquals(listOf("m0", "m1", "m2"), exact.messages.map { it.id })
        assertFalse(exact.hasOlder)
        assertEquals(0L, exact.oldestCursor)
        assertEquals(3, exact.totalCount)
        assertEquals(3, exact.unreadCount)

        val latest = direct.openLatest("room-a", 1) as HistoryLoad.Loaded
        assertEquals(listOf("m2"), latest.messages.map { it.id })
        assertTrue(latest.hasOlder)
        assertEquals(2L, latest.oldestCursor)

        val middle = direct.loadOlder("room-a", 2L, 1) as HistoryLoad.Loaded
        assertEquals(listOf("m1"), middle.messages.map { it.id })
        assertTrue(middle.hasOlder)
        assertEquals(1L, middle.oldestCursor)

        val oldest = direct.loadOlder("room-a", 1L, 1) as HistoryLoad.Loaded
        assertEquals(listOf("m0"), oldest.messages.map { it.id })
        assertFalse(oldest.hasOlder)
        assertNotNull(oldest.oldestCursor)
    }
}
