package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageScanCursor
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.File
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@Suppress("LargeClass")
class BoundedRoomStoreCoverageTest {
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

    private fun clearManifestQuarantine(room: String) {
        File(roomDir(room), "manifest.enc.bak").delete()
    }

    private fun digest(value: String): String = digest(value.toByteArray(Charsets.UTF_8))

    private fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private class TestCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var encryptCalls = 0
        var decryptCalls = 0
        var failOnEncryptNumber: Int? = null
        var failOnDecryptNumber: Int? = null
        var failOnDecryptThrowable: Throwable = IllegalStateException("injected decrypt failure")
        var failAttachmentDecryptWith: Throwable? = null
        var failManifestEncryptWith: Throwable? = null
        var failDecryptWith: Throwable? = null
        var resetKeyCalls = 0

        override fun encryptArtifact(path: String, plain: ByteArray): ByteArray {
            if (path.endsWith("/manifest.enc")) failManifestEncryptWith?.let { throw it }
            return encrypt(plain)
        }

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            if (failOnEncryptNumber == encryptCalls) throw IllegalStateException("injected encrypt failure")
            return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }

        @Suppress("ThrowsCount")
        override fun decrypt(bytes: ByteArray): ByteArray {
            decryptCalls += 1
            failDecryptWith?.let { throw it }
            if (failOnDecryptNumber == decryptCalls) throw failOnDecryptThrowable
            if (bytes.isEmpty() || bytes[0] != key) throw AEADBadTagException("bad ciphertext")
            return bytes.copyOfRange(1, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun decryptArtifact(path: String, bytes: ByteArray): ByteArray {
            if ("attachments" in path) failAttachmentDecryptWith?.let { throw it }
            return decrypt(bytes)
        }

        override fun resetKey() {
            resetKeyCalls += 1
        }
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

    private fun writeLegacy(
        room: String,
        messages: List<ChatMessage>,
        cipher: TestCipher,
        file: File = legacyFile,
        plainText: String? = null,
    ) {
        val text = plainText ?: json.encodeToString(StoredHistory(roomId = room, messages = messages))
        file.parentFile?.mkdirs()
        writePlain(file, text, cipher)
    }

    private fun message(
        index: Int,
        isMine: Boolean = index % 3 == 0,
        status: MessageStatus = if (isMine) MessageStatus.Read else MessageStatus.Delivered,
        sentAt: Long = 1_000L,
        senderId: String? = if (isMine) "me" else "peer",
        recipientKey: String? = null,
        isSystem: Boolean = false,
        imagePending: Boolean = false,
        imageBase64: String? = if (index % 10 == 0) "photo-$index" else null,
    ) = ChatMessage(
        id = "m$index",
        text = "message $index",
        sentAtMillis = sentAt,
        isMine = isMine,
        status = status,
        imageBase64 = imageBase64,
        senderId = senderId,
        recipientKey = recipientKey,
        isSystem = isSystem,
        imagePending = imagePending,
    )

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

    private fun shardFile(room: String, ref: IndexShardRef): File = File(roomDir(room), "index-${ref.id}.enc")

    private fun readShard(room: String, ref: IndexShardRef, cipher: TestCipher): StoredIndexShard {
        val plain = readPlain(shardFile(room, ref), cipher)
        return json.decodeFromString(plain)
    }

    private fun writeShard(room: String, cipher: TestCipher, ref: IndexShardRef, shard: StoredIndexShard) {
        writePlain(shardFile(room, ref), json.encodeToString(shard), cipher)
    }

    private fun entries(room: String, cipher: TestCipher): List<IndexEntry> {
        val manifest = rootManifest(room, cipher)
        return manifest.indexShards.flatMap { readShard(room, it, cipher).entries }
    }

    private fun chunkFile(room: String, chunkId: String): File = File(roomDir(room), "chunk-$chunkId.enc")

    private fun readChunk(room: String, chunkId: String, cipher: TestCipher): StoredChunk {
        val plain = readPlain(chunkFile(room, chunkId), cipher)
        return json.decodeFromString(plain)
    }

    private fun writeChunk(room: String, chunkId: String, cipher: TestCipher, chunk: StoredChunk) {
        writePlain(chunkFile(room, chunkId), json.encodeToString(chunk), cipher)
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
        sentAtMillis: Long = 1_000L,
        attachmentFile: String? = null,
    ) = IndexEntry(
        id = id,
        seq = seq,
        chunkId = chunkId,
        unread = unread,
        mine = mine,
        read = read,
        senderId = senderId,
        pendingImage = pendingImage,
        sentAtMillis = sentAtMillis,
        attachmentFile = attachmentFile,
    )

    @Test
    fun `snapshot append inherits positions without changing the prior blocks`() {
        val original = RoomIndexSnapshot(List(128) { entry("m$it", it.toLong(), "a") })
        val before = legacyManifest("room-a", original)
        assertEquals(127, before.positions["m127"])
        val next = RoomIndexSnapshot(original)
        next[127] = next[127].copy(chunkId = "b")
        next.append(entry("new", 128L, "b"))
        val after = legacyManifest("room-a", next)
        after.inheritPositions(before)
        assertEquals(128, after.positions["new"])
        assertEquals("new", next[128].id)
        assertEquals("a", original[127].chunkId)
        assertNull(before.positions["new"])
        assertThrows(IllegalArgumentException::class.java) { original[128] = next[128] }
        assertThrows(IndexOutOfBoundsException::class.java) { next[129] }
    }

    @Test
    fun `openLatest and loadOlder reject non positive page limits`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))

        assertThrows(IllegalArgumentException::class.java) { direct.openLatest("room-a", 0) }
        assertThrows(IllegalArgumentException::class.java) { direct.openLatest("room-a", -1) }
        assertThrows(IllegalArgumentException::class.java) { direct.loadOlder("room-a", 1L, 0) }
        assertThrows(IllegalArgumentException::class.java) { direct.loadOlder("room-a", 1L, -5) }
    }

    @Test
    fun `sharded manifest with negative shard bucket is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(original.indexShards.single().copy(bucket = -1))))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `sharded manifest with invalid shard id is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        for (badId in listOf("BAD", "A".repeat(32), "short", "")) {
            clearManifestQuarantine("room-a")
            writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(original.indexShards.single().copy(id = badId))))
            assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
            assertTrue("bad shard id '$badId' must be quarantined", File(roomDir("room-a"), "manifest.enc.bak").exists())
        }
    }

    @Test
    fun `sharded manifest with non positive shard entry count is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(original.indexShards.single().copy(entryCount = 0))))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `sharded manifest with invalid shard digest format is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        for (badHash in listOf("z".repeat(64), "abc", "A".repeat(64))) {
            clearManifestQuarantine("room-a")
            writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(original.indexShards.single().copy(sha256 = badHash))))
            assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
            assertTrue("bad shard digest '$badHash' must be quarantined", File(roomDir("room-a"), "manifest.enc.bak").exists())
        }
    }

    @Test
    fun `sharded manifest with duplicate shard buckets is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        val ref = original.indexShards.single()
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(ref, ref)))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `sharded manifest with inline entries is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val original = rootManifest("room-a", cipher)
        val inline = entries("room-a", cipher)
        writeRootManifest("room-a", cipher, original.copy(entries = inline))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `sharded manifest with stale sequence watermark is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val original = rootManifest("room-a", cipher)
        val refWithoutTotals = original.indexShards.single().copy(unreadCount = null)
        writeRootManifest("room-a", cipher, original.copy(nextSequence = 1L, indexShards = listOf(refWithoutTotals)))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `shard digest mismatch is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        val badRef = original.indexShards.single().copy(sha256 = "0".repeat(64), unreadCount = null)
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(badRef)))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `corrupt shard plaintext is rejected`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        val ref = original.indexShards.single()
        val broken = "{not json"
        writePlain(shardFile("room-a", ref), broken, cipher)
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(ref.copy(sha256 = digest(broken)))))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
    }

    @Test
    fun `shard with wrong schema version or room id or bucket is rejected`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        val ref = original.indexShards.single()
        val shard = readShard("room-a", ref, cipher)
        val variants = listOf(
            shard.copy(schemaVersion = 2),
            shard.copy(roomId = "room-b"),
            shard.copy(bucket = 1),
            shard.copy(entries = emptyList()),
        )
        for (variant in variants) {
            val payload = json.encodeToString(variant)
            writePlain(shardFile("room-a", ref), payload, cipher)
            writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(ref.copy(sha256 = digest(payload)))))
            assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        }
    }

    @Test
    fun `shard entry in wrong bucket is rejected`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)
        val ref = original.indexShards.single()
        val shard = readShard("room-a", ref, cipher)
        val badEntry = shard.entries.single().copy(seq = 200L)
        val payload = json.encodeToString(shard.copy(entries = listOf(badEntry)))
        writePlain(shardFile("room-a", ref), payload, cipher)
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(ref.copy(sha256 = digest(payload), entryCount = 1))))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
    }

    @Test
    fun `sharded manifest with null or out of range unread count falls back to full manifest load`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val original = rootManifest("room-a", cipher)
        val ref = original.indexShards.single()
        val variants = listOf(
            ref.copy(unreadCount = null),
            ref.copy(unreadCount = ref.entryCount + 1),
            ref.copy(unreadCount = -1),
        )
        for (variant in variants) {
            writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(variant)))
            val loaded = store(cipher).openRoom("room-a", 10) as HistoryLoad.Loaded
            assertEquals(listOf("m0", "m1"), loaded.messages.map { it.id })
            assertEquals(1, loaded.unreadCount)
        }
    }

    @Test
    fun `empty sharded root returns empty without importing legacy history`() {
        val cipher = TestCipher()
        roomDir("room-a").mkdirs()
        val emptyRoot = RoomManifest(schemaVersion = 3, roomId = "room-a", nextSequence = 0L)
        writePlain(File(roomDir("room-a"), "manifest.enc"), json.encodeToString(emptyRoot), cipher)
        legacyFile.writeBytes(
            cipher.encrypt(
                json.encodeToString(StoredHistory(roomId = "room-a", messages = listOf(message(0))))
                    .toByteArray(Charsets.UTF_8),
            ),
        )

        assertEquals(HistoryLoad.Empty, store(cipher).openRoom("room-a", 10))
        assertEquals(emptyRoot, rootManifest("room-a", cipher))
    }

    @Test
    fun `non serializable manifest root is quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        writePlain(File(roomDir("room-a"), "manifest.enc"), "{broken", cipher)

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `non corrupt decrypt error in manifest root is not quarantined`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = File(roomDir("room-a"), "manifest.enc").readBytes()
        cipher.failOnDecryptNumber = cipher.decryptCalls + 1

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertTrue(original.contentEquals(File(roomDir("room-a"), "manifest.enc").readBytes()))
        assertFalse(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `legacy v2 inline manifest loads entries from chunks`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.single { it.id == "m0" }.chunkId
        val legacy = legacyManifest("room-a", inline)
        // Legacy entries reference the same chunk; cleanup leaves chunks untouched.
        writeRootManifest("room-a", cipher, legacy)

        val loaded = store(cipher).openRoom("room-a", 10) as HistoryLoad.Loaded
        assertEquals(listOf("m0", "m1"), loaded.messages.map { it.id })
        assertTrue(chunkFile("room-a", chunkId).exists())
    }

    @Test
    fun `legacy v2 manifest validation rejects blank ids blank chunk ids unordered sequences and duplicates`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.first().chunkId
        val badManifests = listOf(
            legacyManifest("room-a", listOf(entry("", 0L, chunkId), entry("m1", 1L, chunkId))),
            legacyManifest("room-a", listOf(entry("m0", 0L, "  "), entry("m1", 1L, chunkId))),
            legacyManifest("room-a", listOf(entry("m0", 1L, chunkId), entry("m1", 1L, chunkId))),
            legacyManifest("room-a", listOf(entry("m0", 0L, chunkId), entry("m0", 1L, chunkId), entry("m1", 2L, chunkId))),
        )
        for (bad in badManifests) {
            clearManifestQuarantine("room-a")
            writeRootManifest("room-a", cipher, bad)
            assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
            assertTrue(File(roomDir("room-a"), "manifest.enc.bak").exists())
        }
    }

    @Test
    fun `invalid chunk reference in index is rejected by readChunk`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val inline = entries("room-a", cipher)
        val badChunkIds = listOf("bad", "A".repeat(32), "a".repeat(31), "a".repeat(33))
        for (badId in badChunkIds) {
            writeRootManifest("room-a", cipher, legacyManifest("room-a", listOf(inline.single().copy(chunkId = badId))))
            assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
            assertThrows(CiphertextCorruptedException::class.java) {
                bounded(cipher).findById("room-a", "m0")
            }
        }
    }

    @Test
    fun `chunk with future schema version produces unsupported history`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.first().chunkId
        val chunk = readChunk("room-a", chunkId, cipher)
        writeChunk("room-a", chunkId, cipher, chunk.copy(schemaVersion = 99))

        assertEquals(HistoryLoad.Unsupported(99), store(cipher).openRoom("room-a", 10))
        assertEquals(HistoryLoad.Unsupported(99), store(cipher).loadOlder("room-a", 2L, 10))
        assertNull(store(cipher).findById("room-a", "m0"))
    }

    @Test
    fun `invalid chunk payload is rejected`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        writePlain(chunkFile("room-a", chunkId), "{not json", cipher)

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
    }

    @Test
    fun `attachment index mismatch is rejected on load`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.single().chunkId
        val chunk = readChunk("room-a", chunkId, cipher)
        val badEntry = inline.single().copy(attachmentFile = "att-${"0".repeat(64)}.enc")
        writeRootManifest("room-a", cipher, legacyManifest("room-a", listOf(badEntry)))
        writeChunk("room-a", chunkId, cipher, chunk.copy(messages = chunk.messages.map { it.copy(attachmentFile = null) }))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
    }

    @Test
    fun `invalid attachment reference in stored message is rejected`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.single().chunkId
        val chunk = readChunk("room-a", chunkId, cipher)
        val badName = "bad-attachment.enc"
        writeRootManifest("room-a", cipher, legacyManifest("room-a", listOf(inline.single().copy(attachmentFile = badName))))
        writeChunk("room-a", chunkId, cipher, chunk.copy(messages = chunk.messages.map { it.copy(attachmentFile = badName) }))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
    }

    @Test
    fun `incomplete photo header marked read is downgraded to delivered`() {
        val cipher = TestCipher()
        val msg = message(1, status = MessageStatus.Read, imagePending = true, imageBase64 = null)
        assertTrue(store(cipher).save("room-a", listOf(msg)))

        val loaded = (store(cipher).openRoom("room-a", 10) as HistoryLoad.Loaded).messages.single()

        assertEquals(MessageStatus.Delivered, loaded.status)
    }

    @Test
    fun `findById reports corruption when chunk exists but lacks the indexed record`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.single().chunkId
        writeRootManifest("room-a", cipher, legacyManifest("room-a", listOf(entry("ghost", 0L, chunkId))))

        assertThrows(CiphertextCorruptedException::class.java) {
            bounded(cipher).findById("room-a", "ghost")
        }
    }

    @Test
    fun `findById propagates corruption on invalid chunk id`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val inline = entries("room-a", cipher)
        writeRootManifest("room-a", cipher, legacyManifest("room-a", listOf(inline.single().copy(chunkId = "BAD"))))

        assertThrows(CiphertextCorruptedException::class.java) {
            bounded(cipher).findById("room-a", "m0")
        }
    }

    @Test
    fun `markRead with no matching unread targets returns true without rewriting chunks`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, status = MessageStatus.Read))))

        val before = roomDir("room-a").listFiles().orEmpty().map { it.name }.toSet()
        assertTrue(direct.markRead("room-a", setOf("m0")))
        assertTrue(direct.markRead("room-a", setOf("missing")))

        assertEquals(before, roomDir("room-a").listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test
    fun `markRead preserves unread flags when chunk lacks the indexed target message`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, isMine = false, status = MessageStatus.Delivered))))
        val inline = entries("room-a", cipher)
        val chunkId = inline.single().chunkId
        writeChunk("room-a", chunkId, cipher, readChunk("room-a", chunkId, cipher).copy(messages = emptyList()))

        assertFalse(bounded(cipher).markAllRead("room-a"))
        val updated = entries("room-a", cipher).single()
        assertTrue(updated.unread)
        assertFalse(updated.read)
    }

    @Test
    fun `markRead failure deletes newly written chunk and keeps previous state`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(1, status = MessageStatus.Delivered))))
        val before = roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") }
        val indexBefore = roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("index-") }

        // Chunk rewrite + index shard rewrite + manifest root commit.
        cipher.failOnEncryptNumber = cipher.encryptCalls + 3
        assertFalse(direct.markAllRead("room-a"))

        assertEquals(before, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") })
        assertEquals(indexBefore, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("index-") })
        assertEquals(MessageStatus.Delivered, store(cipher).load("room-a").single().status)
    }

    @Test
    fun `markRead on absent manifest succeeds only without quarantine`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(direct.markRead("room-a", setOf("m0")))
        roomDir("room-a").mkdirs()
        File(roomDir("room-a"), "manifest.enc").writeBytes(byteArrayOf(1, 2, 3))
        File(roomDir("room-a"), "manifest.enc.bak").writeText("quarantine")
        assertThrows(java.io.IOException::class.java) {
            direct.markRead("room-a", setOf("m0"))
        }
    }

    @Test
    fun `findReadReceiptTargets uses fast path and legacy sender fallback`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        val stored = readChunk("room-a", chunkId, cipher).messages.single().message
        val fast = entry("fast", 10L, chunkId, read = true, senderId = "fast-sender")
        val legacyRead = entry("legacy-read", 11L, chunkId, read = true, senderId = null)
        val legacyUnreadFalse = entry("legacy-unread", 12L, chunkId, unread = false, senderId = null)
        val missing = entry("missing", 13L, chunkId, unread = false, senderId = null)
        val blankSender = entry("blank-sender", 14L, chunkId, unread = false, senderId = null)
        val legacyRows = listOf(fast, legacyRead, legacyUnreadFalse, missing, blankSender)
        val incoming = stored.copy(isMine = false)
        val chunkMessages = listOf(
            incoming.copy(id = "fast", status = MessageStatus.Read, senderId = "fast-sender"),
            incoming.copy(id = "legacy-read", status = MessageStatus.Read, senderId = "legacy-peer-1"),
            incoming.copy(id = "legacy-unread", status = MessageStatus.Read, senderId = "legacy-peer-2"),
            incoming.copy(id = "blank-sender", status = MessageStatus.Read, senderId = "   "),
            incoming.copy(id = "unread", status = MessageStatus.Delivered, senderId = "peer-3"),
            incoming.copy(id = "system", status = MessageStatus.Read, isSystem = true, senderId = "sys"),
            incoming.copy(id = "mine", status = MessageStatus.Read, isMine = true, senderId = "me"),
            incoming.copy(id = "incomplete", status = MessageStatus.Read, imagePending = true, senderId = "peer-4"),
        )
        val allEntries = legacyRows + listOf(
            entry("unread", 15L, chunkId, unread = false, senderId = null),
            entry("system", 16L, chunkId, unread = false, senderId = null),
            entry("mine", 17L, chunkId, mine = true, senderId = null),
            entry("incomplete", 18L, chunkId, unread = false, senderId = null, pendingImage = true),
        )
        writeChunk("room-a", chunkId, cipher, StoredChunk(roomId = "room-a", messages = chunkMessages.map { StoredMessage(it) }))
        writeRootManifest("room-a", cipher, legacyManifest("room-a", allEntries, nextSequence = 20L))

        assertEquals(
            listOf("fast" to "fast-sender", "legacy-read" to "legacy-peer-1", "legacy-unread" to "legacy-peer-2"),
            direct.findReadReceiptTargets("room-a"),
        )
    }

    @Test
    fun `retry and read receipt scans return all rows in bounded pages`() {
        val cipher = TestCipher()
        val retries = (0 until 121).map { index ->
            message(index, isMine = true, status = MessageStatus.Failed, sentAt = index.toLong(), imageBase64 = null)
        }
        val receipts = (0 until 121).map { index ->
            message(
                index = 1_000 + index,
                isMine = false,
                status = MessageStatus.Read,
                sentAt = index.toLong(),
                senderId = "peer-$index",
                imageBase64 = null,
            )
        }
        assertTrue(store(cipher).save("room-a", retries + receipts))
        val direct = bounded(cipher)

        val retryIds = mutableListOf<String>()
        var retryCursor: MessageScanCursor? = null
        var retryPages = 0
        do {
            val page = direct.findRetryableIdsPage("room-a", 0L, null, retryCursor, limit = 50)
            retryIds += page.items
            retryCursor = page.nextCursor
            retryPages += 1
        } while (retryCursor != null)

        val readTargets = mutableListOf<Pair<String, String>>()
        var readCursor: MessageScanCursor? = null
        var readPages = 0
        do {
            val page = direct.findReadReceiptTargetsPage("room-a", readCursor, limit = 50)
            readTargets += page.items
            readCursor = page.nextCursor
            readPages += 1
        } while (readCursor != null)

        assertEquals(121, retryIds.size)
        assertEquals(3, retryPages)
        assertEquals(121, readTargets.size)
        assertEquals(3, readPages)
    }

    @Test
    fun `missing explicitly flagged retry row reports corruption`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        val missing = entry("ghost", 0L, chunkId, mine = true).copy(failed = true)
        writeRootManifest("room-a", cipher, legacyManifest("room-a", listOf(missing)))
        assertThrows(CiphertextCorruptedException::class.java) {
            bounded(cipher).findRetryableMine("room-a", sinceMillis = 0L)
        }
    }

    @Test
    fun `findRetryableMine handles legacy delivered flag fallback and missing chunk rows`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        val stored = readChunk("room-a", chunkId, cipher).messages.single().message
        val rows = listOf(
            entry("legacy", 10L, chunkId, mine = true, sentAtMillis = 5_000L),
            entry("recent-flag", 11L, chunkId, mine = true, sentAtMillis = 100L).copy(failed = true, recipientKey = "peer-9"),
            entry("missing", 12L, chunkId, mine = true, sentAtMillis = 5_000L),
            entry("already-read", 13L, chunkId, mine = true, sentAtMillis = 5_000L),
        )
        writeChunk(
            "room-a",
            chunkId,
            cipher,
            StoredChunk(
                roomId = "room-a",
                messages = listOf(
                    StoredMessage(stored.copy(id = "legacy", status = MessageStatus.Sent, isMine = true, sentAtMillis = 5_000L)),
                    StoredMessage(
                        stored.copy(
                            id = "recent-flag",
                            status = MessageStatus.Failed,
                            isMine = true,
                            sentAtMillis = 100L,
                            recipientKey = "peer-9",
                        ),
                    ),
                    StoredMessage(stored.copy(id = "already-read", status = MessageStatus.Read, isMine = true)),
                ),
            ),
        )
        writeRootManifest("room-a", cipher, legacyManifest("room-a", rows, nextSequence = 20L))

        assertEquals(
            listOf("recent-flag", "legacy"),
            direct.findRetryableMine("room-a", sinceMillis = 1_000L, recipientKey = "peer-9").map { it.id },
        )
        assertTrue(direct.findRetryableMine("room-a", sinceMillis = 10_000L).isEmpty())
    }

    @Test
    fun `upsertMessages fails and cleans up when a message is missing from its chunk`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"))))
        val chunkId = entries("room-a", cipher).single().chunkId
        writeChunk("room-a", chunkId, cipher, readChunk("room-a", chunkId, cipher).copy(messages = emptyList()))

        assertFalse(direct.upsertMessages("room-a", listOf(message(0, imageBase64 = "photo"))))
        assertEquals(1, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") })
    }

    @Test
    fun `deleteMessages fails and cleans up when the remaining chunk is incomplete`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val chunkIds = entries("room-a", cipher).map { it.chunkId }.distinct()
        assertEquals(1, chunkIds.size)
        val chunkId = chunkIds.single()
        writeChunk("room-a", chunkId, cipher, readChunk("room-a", chunkId, cipher).copy(messages = emptyList()))
        val before = roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") }

        assertFalse(direct.deleteMessages("room-a", setOf("m0")))
        assertEquals(before, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") })
    }

    @Test
    fun `cleanupUnreferenced removes orphans and all sidecars but keeps unknown files and directories`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"))))
        val room = roomDir("room-a")
        val orphanChunk = "a".repeat(32)
        val orphanIndex = "b".repeat(32)
        val orphanAtt = "att-${"c".repeat(64)}.enc"
        val attachments = File(room, "attachments")
        val sidecars = listOf(
            File(room, "chunk-$orphanChunk.enc"),
            File(room, "chunk-$orphanChunk.enc.tmp"),
            File(room, "chunk-$orphanChunk.enc.tmp.write"),
            File(room, "chunk-$orphanChunk.enc.bak"),
            File(room, "index-$orphanIndex.enc"),
            File(room, "index-$orphanIndex.enc.bak"),
            File(attachments, orphanAtt),
            File(attachments, orphanAtt + ".tmp"),
        )
        sidecars.forEach { it.writeText("orphan") }
        val unknown = File(room, "notes.txt").apply { writeText("keep") }
        val subdir = File(room, "extra-dir").apply { assertTrue(mkdirs()) }

        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"), message(1))))

        sidecars.forEach { assertFalse("orphan ${it.name} must be deleted", it.exists()) }
        assertTrue(unknown.exists())
        assertTrue(subdir.exists())
        assertEquals(listOf("m0", "m1"), store(cipher).load("room-a").map { it.id })
    }

    @Test
    fun `deleteUnreferencedAttachments removes attachments only when no entry references them`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "shared"), message(1, imageBase64 = "shared"))))
        val attachments = File(roomDir("room-a"), "attachments")
        assertEquals(1, attachments.listFiles().orEmpty().size)

        assertTrue(direct.deleteMessages("room-a", setOf("m0")))
        assertEquals(1, attachments.listFiles().orEmpty().size)
        assertTrue(direct.deleteMessages("room-a", setOf("m1")))
        assertEquals(0, attachments.listFiles().orEmpty().size)
    }

    @Test
    fun `only manifest tmp write sidecar blocks open and avoids quarantining`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        roomDir("room-a").mkdirs()
        File(roomDir("room-a"), "manifest.enc.tmp.write").writeText("incomplete")

        assertThrows(java.io.IOException::class.java) { direct.openLatest("room-a", 10) }
        assertFalse(File(roomDir("room-a"), "manifest.enc.bak").exists())
    }

    @Test
    fun `corrupt primary manifest with existing bak is not overwritten`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val dir = roomDir("room-a")
        val backup = File(dir, "manifest.enc.bak")
        backup.writeBytes("preserved".toByteArray())
        File(dir, "manifest.enc").writeBytes(byteArrayOf(1, 2, 3))

        assertEquals(HistoryLoad.Error, store(cipher).openRoom("room-a", 10))
        assertEquals("preserved", backup.readText())
    }

    @Test
    fun `manifest cache retains only the two most recently used rooms`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        for (room in listOf("room-a", "room-b", "room-c")) {
            assertTrue(store(cipher).save(room, listOf(message(0))))
        }
        assertEquals(3, root.listFiles().orEmpty().count { it.isDirectory && it.name.startsWith("room-") })

        RoomStoreDiagnostics.reset()
        val beforeMisses = RoomStoreDiagnostics.snapshot()
        for (room in listOf("room-a", "room-b", "room-c")) {
            assertEquals("m0", direct.findById(room, "m0")?.id)
        }
        val misses = RoomStoreDiagnostics.delta(beforeMisses)
        assertEquals(3L, misses.getValue("manifest_reads"))
        assertEquals(0L, misses.getValue("manifest_cache_hits"))

        val beforeHit = RoomStoreDiagnostics.snapshot()
        assertEquals("m0", direct.findById("room-b", "m0")?.id)
        val hit = RoomStoreDiagnostics.delta(beforeHit)
        assertEquals(1L, hit.getValue("manifest_cache_hits"))
        assertEquals(0L, hit.getValue("manifest_reads"))

        // room-a is the eldest entry after touching room-b, so it was evicted.
        val beforeEvicted = RoomStoreDiagnostics.snapshot()
        assertEquals("m0", direct.findById("room-a", "m0")?.id)
        val evicted = RoomStoreDiagnostics.delta(beforeEvicted)
        assertEquals(0L, evicted.getValue("manifest_cache_hits"))
        assertEquals(1L, evicted.getValue("manifest_reads"))
    }

    @Test
    fun `diagnostics snapshot and delta reflect bounded store activity`() {
        RoomStoreDiagnostics.reset()
        val before = RoomStoreDiagnostics.snapshot()
        assertTrue(before.values.all { it == 0L })

        assertTrue(store().save("room-a", listOf(message(0))))

        val delta = RoomStoreDiagnostics.delta(before)
        assertTrue(delta.getValue("manifests_written") > 0)
        assertTrue(delta.getValue("chunks_written") > 0)
        RoomStoreDiagnostics.reset()
        assertTrue(RoomStoreDiagnostics.snapshot().values.all { it == 0L })
    }

    @Test
    fun `openLatest imports a per-room legacy source without touching the shared legacy file`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        writeLegacy("room-other", listOf(message(9, isMine = false)), cipher, file = legacyFile)
        val sharedBytes = legacyFile.readBytes()
        val perRoom = File(root, "history-${digest("room-a")}.enc")
        writeLegacy("room-a", listOf(message(0, isMine = false)), cipher, file = perRoom)

        val loaded = direct.openLatest("room-a", 10) as HistoryLoad.Loaded
        assertEquals(listOf("m0"), loaded.messages.map { it.id })
        assertFalse(perRoom.exists())
        assertTrue(sharedBytes.contentEquals(legacyFile.readBytes()))
    }

    @Test
    fun `loadOlder returns Empty for unknown rooms and cursors before all entries`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertEquals(HistoryLoad.Empty, direct.loadOlder("room-a", 5L, 10))

        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1), message(2))))
        assertTrue(direct.openLatest("room-a", 10) is HistoryLoad.Loaded)
        assertEquals(HistoryLoad.Empty, direct.loadOlder("room-a", 0L, 10))
    }

    @Test
    fun `loadAll collects multiple pages and recomputes unread count`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        val messages = (0 until 140).map { index ->
            message(
                index,
                isMine = index % 7 == 0,
                isSystem = index % 11 == 0,
                status = if (index % 4 == 0) MessageStatus.Read else MessageStatus.Delivered,
            )
        }
        assertTrue(store(cipher).save("room-a", messages))

        val all = direct.loadAll("room-a") as HistoryLoad.Loaded
        assertEquals(messages.map { it.id }, all.messages.map { it.id })
        assertFalse(all.hasOlder)
        assertEquals(0L, all.oldestCursor)
        assertEquals(messages.count { !it.isMine && !it.isSystem && it.status != MessageStatus.Read }, all.unreadCount)
    }

    @Test
    fun `loadAll propagates an unreadable latest page`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        writePlain(chunkFile("room-a", chunkId), "{broken", cipher)

        assertThrows(CiphertextCorruptedException::class.java) { bounded(cipher).loadAll("room-a") }
    }

    @Test
    fun `roomHasData reflects committed room contents`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertFalse(direct.roomHasData("room-a"))

        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        assertTrue(direct.roomHasData("room-a"))

        assertTrue(direct.deleteMessages("room-a", setOf("m0")))
        assertFalse(direct.roomHasData("room-a"))
    }

    @Test
    fun `replaceAll splits large histories into several chunks and rewrites an existing room`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(direct.replaceAll("room-a", (0 until 60).map { message(it) }))
        assertEquals((0 until 60).map { "m$it" }, (direct.loadAll("room-a") as HistoryLoad.Loaded).messages.map { it.id })
        assertTrue(roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") && it.name.endsWith(".enc") } >= 2)

        assertTrue(direct.replaceAll("room-a", listOf(message(200), message(201))))
        assertEquals(listOf("m200", "m201"), (direct.loadAll("room-a") as HistoryLoad.Loaded).messages.map { it.id })
        assertEquals(1, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") && it.name.endsWith(".enc") })
    }

    @Test
    fun `replaceAll keeps attachments shared by the replacement and drops stale ones`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "shared"), message(1, imageBase64 = "stale"))))
        val attachments = File(roomDir("room-a"), "attachments")
        assertEquals(2, attachments.listFiles().orEmpty().size)

        assertTrue(direct.replaceAll("room-a", listOf(message(2, imageBase64 = "shared"))))
        val remaining = attachments.listFiles().orEmpty()
        assertEquals(1, remaining.size)
        assertEquals("shared", readPlain(remaining.single(), cipher))
        assertEquals("shared", (direct.loadAll("room-a") as HistoryLoad.Loaded).messages.single().imageBase64)
    }

    @Test
    fun `replaceAll rolls back and preserves committed data when attachment verification fails`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"))))
        // Decrypts before verification: previous manifest + shard, then replacement
        // chunk, then the replacement attachment which must fail here.
        cipher.failOnDecryptNumber = cipher.decryptCalls + 4

        assertFalse(direct.replaceAll("room-a", listOf(message(1, imageBase64 = "photo"))))
        assertEquals(listOf("m0"), store(cipher).load("room-a").map { it.id })
        assertEquals("photo", store(cipher).load("room-a").single().imageBase64)
        assertEquals(1, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("chunk-") && it.name.endsWith(".enc") })
    }

    @Test
    fun `migration pending tail blocks writes until explicit clear`() {
        val cipher = TestCipher()
        val direct = bounded(cipher, renameDirectory = { _, _ -> false })
        val legacy = (0..4).map { message(it) }
        writeLegacy("room-a", legacy, cipher)

        val loaded = direct.openLatest("room-a", 2) as HistoryLoad.Loaded
        assertTrue(loaded.migrationPending)
        assertEquals(listOf("m3", "m4"), loaded.messages.map { it.id })
        assertEquals(5, loaded.totalCount)
        assertFalse(loaded.hasOlder)
        assertNull(loaded.oldestCursor)
        assertTrue(legacyFile.exists())
        assertFalse(direct.upsertMessages("room-a", listOf(message(9))))
        assertFalse(direct.deleteMessages("room-a", setOf("m0")))
        assertFalse(direct.markAllRead("room-a"))
        assertNull(direct.unreadCount("room-a"))
        assertNull(direct.unreadIncompleteCount("room-a"))

        assertTrue(legacyFile.delete())
        assertTrue(direct.clearAll())
        assertEquals(0, direct.unreadCount("room-a"))
        assertEquals(0, direct.unreadIncompleteCount("room-a"))
        assertTrue(direct.upsertMessages("room-a", listOf(message(9))))
    }

    @Test
    fun `cancellation during manifest commit is rethrown by upsert delete and markRead`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(1, status = MessageStatus.Delivered))))

        val dir = roomDir("room-a")
        fun artifacts() = dir.walkTopDown().filter(File::isFile).map { it.relativeTo(dir).path }.toSet()
        fun cancelled(operation: () -> Unit) {
            val before = artifacts()
            cipher.failManifestEncryptWith = kotlinx.coroutines.CancellationException("commit cancelled")
            assertThrows(kotlinx.coroutines.CancellationException::class.java) { operation() }
            cipher.failManifestEncryptWith = null
            assertEquals(before, artifacts())
        }

        cancelled { direct.upsertMessages("room-a", listOf(message(2).copy(imageBase64 = "new photo"))) }
        assertTrue(direct.markAllRead("room-a"))
        assertTrue(direct.upsertMessages("room-a", listOf(message(2, status = MessageStatus.Delivered))))
        cancelled { direct.deleteMessages("room-a", setOf("m1")) }
        cancelled { direct.markRead("room-a", setOf("m2")) }
        val loaded = store(cipher).load("room-a")
        assertEquals(listOf("m1", "m2"), loaded.map { it.id })
        assertEquals(MessageStatus.Delivered, loaded.single { it.id == "m2" }.status)
    }

    @Test
    fun `upsert refuses to overwrite a matching legacy room source`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        val perRoomLegacy = File(root, "history-${digest("room-l")}.enc")
        writeLegacy("room-l", listOf(message(0)), cipher, file = perRoomLegacy)

        assertFalse(direct.upsertMessages("room-l", listOf(message(0))))
        assertTrue(perRoomLegacy.exists())
        val imported = direct.openLatest("room-l", 10) as HistoryLoad.Loaded
        assertEquals(listOf("m0"), imported.messages.map { it.id })
        assertFalse(perRoomLegacy.exists())
    }

    @Test
    fun `deleteMessages and markRead distinguish clean and legacy rooms`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        writeLegacy("room-l", listOf(message(0)), cipher)

        assertTrue(direct.deleteMessages("room-clean", setOf("ghost")))
        assertTrue(direct.markRead("room-clean", setOf("ghost")))
        assertFalse(direct.deleteMessages("room-l", setOf("m0")))
        assertFalse(direct.markRead("room-l", setOf("m0")))
    }

    @Test
    fun `deleteMessages ignores empty and unknown id sets without rewriting chunks`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val before = roomDir("room-a").listFiles().orEmpty().map { it.name }.toSet()

        assertTrue(direct.deleteMessages("room-a", emptySet()))
        assertTrue(direct.deleteMessages("room-a", setOf("ghost")))
        assertEquals(before, roomDir("room-a").listFiles().orEmpty().map { it.name }.toSet())
    }

    @Test
    fun `unread counts distinguish missing rooms legacy sources and incomplete photo headers`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertEquals(0, direct.unreadCount("absent"))
        assertEquals(0, direct.unreadIncompleteCount("absent"))

        assertTrue(
            store(cipher).save(
                "room-a",
                listOf(
                    message(0, isMine = false, status = MessageStatus.Delivered),
                    message(1, isMine = false, status = MessageStatus.Read),
                    message(2, status = MessageStatus.Delivered, imagePending = true, imageBase64 = null),
                    message(3, isMine = true, status = MessageStatus.Sent),
                ),
            ),
        )
        assertEquals(2, direct.unreadCount("room-a"))
        assertEquals(1, direct.unreadIncompleteCount("room-a"))

        writeLegacy("room-l", listOf(message(0)), cipher)
        assertNull(direct.unreadCount("room-l"))
        assertNull(direct.unreadIncompleteCount("room-l"))
    }

    @Test
    fun `findRetryableMine matches recipient key for older flagged rows and skips read status`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        val base = readChunk("room-a", chunkId, cipher).messages.single().message.copy(isMine = true)
        writeChunk(
            "room-a",
            chunkId,
            cipher,
            StoredChunk(
                roomId = "room-a",
                messages = listOf(
                    StoredMessage(
                        base.copy(
                            id = "old-flagged",
                            status = MessageStatus.Failed,
                            sentAtMillis = 100L,
                            recipientKey = "peer-1",
                        ),
                    ),
                    StoredMessage(base.copy(id = "read-row", status = MessageStatus.Read, sentAtMillis = 9_000L)),
                ),
            ),
        )
        writeRootManifest(
            "room-a",
            cipher,
            legacyManifest(
                "room-a",
                listOf(
                    entry("old-flagged", 0L, chunkId, mine = true, sentAtMillis = 100L)
                        .copy(failed = true, recipientKey = "peer-1"),
                    entry("read-row", 1L, chunkId, mine = true, sentAtMillis = 9_000L)
                        .copy(read = true),
                ),
                nextSequence = 2L,
            ),
        )

        assertEquals(emptyList<String>(), direct.findRetryableMine("room-a", sinceMillis = 1_000L).map { it.id })
        assertEquals(
            listOf("old-flagged"),
            direct.findRetryableMine("room-a", sinceMillis = 1_000L, recipientKey = "peer-1").map { it.id },
        )
    }

    @Test
    fun `findReadReceiptTargets ignores missing manifest and missing chunk rows`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(direct.findReadReceiptTargets("absent").isEmpty())

        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        writeRootManifest(
            "room-a",
            cipher,
            legacyManifest("room-a", listOf(entry("ghost", 0L, chunkId, read = true, senderId = null))),
        )
        assertTrue(direct.findReadReceiptTargets("room-a").isEmpty())
    }

    @Test
    fun `manifest validation rejects unsupported schema and shard entry count mismatch`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val original = rootManifest("room-a", cipher)

        writeRootManifest("room-a", cipher, original.copy(schemaVersion = 99))
        assertThrows(UnsupportedRoomHistoryException::class.java) { direct.openLatest("room-a", 10) }

        val badCount = original.indexShards.single().copy(entryCount = 5, unreadCount = 1)
        writeRootManifest("room-a", cipher, original.copy(indexShards = listOf(badCount)))
        assertThrows(CiphertextCorruptedException::class.java) { direct.openLatest("room-a", 10) }
    }

    @Test
    fun `openLatest rejects a manifest whose sequence watermark is stale`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0), message(1))))
        val original = rootManifest("room-a", cipher)
        writeRootManifest("room-a", cipher, original.copy(nextSequence = 1L))

        assertThrows(CiphertextCorruptedException::class.java) { direct.findById("room-a", "m0") }
    }

    @Test
    fun `importLegacy ignores legacy history bound to a different room`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        writeLegacy("room-other", listOf(message(0)), cipher)

        assertEquals(HistoryLoad.Empty, direct.openLatest("room-a", 10))
        assertTrue(legacyFile.exists())
    }

    @Test
    fun `readLegacyTail reports Error for malformed legacy messages after staging failure`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        val first = """{"id":"m0","text":"hello","sentAtMillis":1000,"isMine":false,"status":"Delivered","imageBase64":"photo"}"""
        val legacyJson = """{"roomId":"room-a","schemaVersion":1,"messages":[$first,{"id":123}]}"""
        writeLegacy("room-a", emptyList(), cipher, plainText = legacyJson)
        cipher.failOnEncryptNumber = cipher.encryptCalls + 1

        assertEquals(HistoryLoad.Error, direct.openLatest("room-a", 10))
        // The unreadable legacy source is moved to quarantine rather than deleted or kept active.
        assertFalse(legacyFile.exists())
        assertTrue(File(legacyFile.parentFile, legacyFile.name + ".bak").exists())
        assertFalse(root.listFiles().orEmpty().any { it.name.contains(".staging-") })
    }

    @Test
    fun `staging attachment verification failure falls back to bounded legacy tail`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        writeLegacy("room-a", (0 until 4).map { message(it, imageBase64 = "photo-$it") }, cipher)
        // First encryption during staging fails; readLegacyTail replays without writing.
        cipher.failOnEncryptNumber = cipher.encryptCalls + 1

        val loaded = direct.openLatest("room-a", 3) as HistoryLoad.Loaded
        assertTrue(loaded.migrationPending)
        assertEquals(listOf("m1", "m2", "m3"), loaded.messages.map { it.id })
        assertEquals(4, loaded.totalCount)
        assertTrue(legacyFile.exists())
    }

    @Test
    fun `writeManifest failure removes freshly created shards and leaves previous state readable`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val indexFilesBefore = roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("index-") }

        // Chunk write, new shard write, then fail root manifest encryption.
        cipher.failOnEncryptNumber = cipher.encryptCalls + 3
        assertFalse(direct.upsertMessages("room-a", listOf(message(1))))

        assertEquals(indexFilesBefore, roomDir("room-a").listFiles().orEmpty().count { it.name.startsWith("index-") })
        assertEquals(listOf("m0"), store(cipher).load("room-a").map { it.id })
    }

    @Test
    fun `markRead fails without rewriting when the chunk lacks the indexed target`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(
            store(cipher).save(
                "room-a",
                listOf(message(0, status = MessageStatus.Delivered), message(1, status = MessageStatus.Delivered)),
            ),
        )
        val chunkId = entries("room-a", cipher).first().chunkId
        val base = readChunk("room-a", chunkId, cipher).messages.map { it.message }
        writeChunk("room-a", chunkId, cipher, StoredChunk(roomId = "room-a", messages = listOf(StoredMessage(base[0]))))
        writeRootManifest(
            "room-a",
            cipher,
            legacyManifest(
                "room-a",
                entries("room-a", cipher).map { it.copy(unread = true) },
                nextSequence = 2L,
            ),
        )
        val directory = roomDir("room-a")
        val chunksBefore = directory.listFiles().orEmpty().count { it.name.startsWith("chunk-") }
        val manifest = File(directory, "manifest.enc")
        val before = manifest.readBytes()

        assertFalse(direct.markRead("room-a", setOf("m1")))
        assertEquals(chunksBefore, directory.listFiles().orEmpty().count { it.name.startsWith("chunk-") })
        assertTrue("a missing record must leave the entire index untouched", before.contentEquals(manifest.readBytes()))
    }

    @Test
    fun `cleanupOrphanedStagingOnce removes orphan staging directories once`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        val orphan = File(root, "room-${digest("room-a")}.staging-123e4567-e89b-42d3-a456-426614174000")
        File(orphan, "attachments").mkdirs()
        File(orphan, "manifest.enc").writeText("partial")
        val unrelated = File(root, "room-${digest("room-b")}.staging-not-a-uuid")
        unrelated.mkdirs()

        assertEquals(HistoryLoad.Empty, direct.openLatest("room-a", 10))
        assertFalse(orphan.exists())
        assertTrue(unrelated.exists())
    }

    @Test
    fun `clearAll returns false on listing failure and deletes only known artifacts`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        legacyFile.writeBytes(cipher.encrypt("legacy".toByteArray(Charsets.UTF_8)))
        val unknown = File(root, "notes.txt").apply { writeText("keep") }
        assertFalse(bounded(cipher, listFiles = { null }).clearAll())
        assertTrue(legacyFile.exists())

        assertTrue(bounded(cipher).clearAll())
        assertTrue(unknown.exists())
        assertEquals(1, root.listFiles().orEmpty().size)
    }

    @Test
    fun `upsert failure after chunk and attachment writes rolls back new artifacts`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"))))
        val direct = bounded(cipher)
        val room = roomDir("room-a")
        val oldChunks = room.listFiles().orEmpty().filter { it.name.startsWith("chunk-") }.map { it.name }.toSet()
        val attachments = File(room, "attachments")
        val oldAttachments = attachments.listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(1, oldChunks.size)
        assertEquals(1, oldAttachments.size)

        cipher.failManifestEncryptWith = IllegalStateException("manifest commit failed")
        assertFalse(direct.upsertMessages("room-a", listOf(message(0).copy(text = "edited", imageBase64 = "new-photo"))))
        cipher.failManifestEncryptWith = null

        assertEquals(oldChunks, room.listFiles().orEmpty().filter { it.name.startsWith("chunk-") }.map { it.name }.toSet())
        assertEquals(oldAttachments, attachments.listFiles().orEmpty().map { it.name }.toSet())
        assertEquals(1, room.listFiles().orEmpty().count { it.name.startsWith("index-") })
        val rolledBack = store(cipher).load("room-a").single()
        assertEquals("message 0", rolledBack.text)
        assertEquals("photo", rolledBack.imageBase64)
    }

    @Test
    fun `upsert repairs a corrupt shared attachment before committing another reference`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "shared"))))
        val attachment = File(roomDir("room-a"), "attachments/att-${digest("shared")}.enc")
        attachment.writeBytes(cipher.encrypt("damaged".toByteArray(Charsets.UTF_8)))

        assertTrue(bounded(cipher).upsertMessages("room-a", listOf(message(1, imageBase64 = "shared"))))

        val reopened = store(cipher)
        assertEquals("shared", reopened.lookup("room-a", "m0").getOrThrow()?.imageBase64)
        assertEquals("shared", reopened.lookup("room-a", "m1").getOrThrow()?.imageBase64)
    }

    @Test
    fun `upsert validates a shared existing attachment once per batch`() {
        val cipher = TestCipher()
        val messages = listOf(
            message(0, imageBase64 = "shared"),
            message(1, imageBase64 = "shared"),
        )
        assertTrue(store(cipher).save("room-a", messages))
        RoomStoreDiagnostics.reset()

        assertTrue(bounded(cipher).upsertMessages("room-a", messages.map { it.copy(text = "updated") }))

        assertEquals(1L, RoomStoreDiagnostics.snapshot()["attachments_read"])
    }

    @Test
    fun `upsert does not replace an attachment when reading fails`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "shared"))))
        val attachment = File(roomDir("room-a"), "attachments/att-${digest("shared")}.enc")
        val originalBytes = cipher.encrypt("damaged".toByteArray(Charsets.UTF_8))
        attachment.writeBytes(originalBytes)
        cipher.failAttachmentDecryptWith = IllegalStateException("key unavailable")

        assertFalse(bounded(cipher).upsertMessages("room-a", listOf(message(1, imageBase64 = "shared"))))

        assertTrue(originalBytes.contentEquals(attachment.readBytes()))
        assertNull(store(cipher).findById("room-a", "m1"))
    }

    @Test
    fun `upsert keeps a corrupt attachment when atomic repair write fails`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "shared"))))
        val attachment = File(roomDir("room-a"), "attachments/att-${digest("shared")}.enc")
        val originalBytes = cipher.encrypt("damaged".toByteArray(Charsets.UTF_8))
        attachment.writeBytes(originalBytes)
        cipher.failOnEncryptNumber = cipher.encryptCalls + 1

        assertFalse(bounded(cipher).upsertMessages("room-a", listOf(message(1, imageBase64 = "shared"))))

        assertTrue(originalBytes.contentEquals(attachment.readBytes()))
        assertNull(store(cipher).findById("room-a", "m1"))
    }

    @Test
    fun `deleteMessages ignores malformed referenced chunk and attachment names`() {
        val cipher = TestCipher()
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"))))
        val inline = entries("room-a", cipher)
        val validChunkId = inline.single().chunkId
        writeRootManifest(
            "room-a",
            cipher,
            legacyManifest(
                "room-a",
                listOf(
                    inline.single(),
                    entry("ghost", 1L, "BAD", attachmentFile = "bad-name.enc"),
                ),
            ),
        )

        assertTrue(bounded(cipher).deleteMessages("room-a", setOf("ghost")))
        assertTrue(File(roomDir("room-a"), "chunk-$validChunkId.enc").exists())
        val loaded = store(cipher).load("room-a").single()
        assertEquals("m0", loaded.id)
        assertEquals("photo", loaded.imageBase64)
    }

    @Test
    fun `replaceAll cleanupUnreferenced removes orphan chunks shards and attachments`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, imageBase64 = "photo"))))
        val room = roomDir("room-a")
        val attachments = File(room, "attachments")
        val orphanChunk = File(room, "chunk-${"a".repeat(32)}.enc")
        val orphanShard = File(room, "index-${"b".repeat(32)}.enc")
        val orphanAttachment = File(attachments, "att-${"c".repeat(64)}.enc")
        listOf(orphanChunk, orphanShard, orphanAttachment).forEach { it.writeText("orphan") }

        assertTrue(direct.replaceAll("room-a", listOf(message(1))))

        assertFalse(orphanChunk.exists())
        assertFalse(orphanShard.exists())
        assertFalse(orphanAttachment.exists())
        assertEquals(0, attachments.listFiles().orEmpty().size)
    }

    @Test
    fun `findRetryableMine includes sending sent and delivered rows with recipient fallback`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0))))
        val chunkId = entries("room-a", cipher).single().chunkId
        val base = readChunk("room-a", chunkId, cipher).messages.single().message.copy(isMine = true)
        writeChunk(
            "room-a",
            chunkId,
            cipher,
            StoredChunk(
                roomId = "room-a",
                messages = listOf(
                    StoredMessage(base.copy(id = "sending", status = MessageStatus.Sending, sentAtMillis = 100L, recipientKey = "peer-2")),
                    StoredMessage(base.copy(id = "sent", status = MessageStatus.Sent, sentAtMillis = 200L, recipientKey = "peer-2")),
                    StoredMessage(
                        base.copy(
                            id = "delivered",
                            status = MessageStatus.Delivered,
                            sentAtMillis = 300L,
                            recipientKey = "peer-2",
                        ),
                    ),
                ),
            ),
        )
        writeRootManifest(
            "room-a",
            cipher,
            legacyManifest(
                "room-a",
                listOf(
                    entry("sending", 0L, chunkId, mine = true, sentAtMillis = 100L).copy(sending = true, recipientKey = "peer-2"),
                    entry("sent", 1L, chunkId, mine = true, sentAtMillis = 200L).copy(sent = true, recipientKey = "peer-2"),
                    entry("delivered", 2L, chunkId, mine = true, sentAtMillis = 300L).copy(delivered = true, recipientKey = "peer-2"),
                ),
                nextSequence = 3L,
            ),
        )

        assertEquals(
            listOf("sending", "sent", "delivered"),
            direct.findRetryableMine("room-a", sinceMillis = 1_000L, recipientKey = "peer-2").map { it.id },
        )
    }

    @Test
    fun `importLegacy rethrows cancellation raised while replaying the legacy tail`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        writeLegacy("room-a", listOf(message(0, isMine = false, imageBase64 = "photo")), cipher)
        // Decrypts: #1 header, #2 staging pass; encrypt #2 fails on staging attachment,
        // then readLegacyTail replay decrypt #3 is cancelled.
        cipher.failOnEncryptNumber = cipher.encryptCalls + 1
        cipher.failOnDecryptNumber = 3
        cipher.failOnDecryptThrowable = kotlinx.coroutines.CancellationException("tail cancelled")

        assertThrows(kotlinx.coroutines.CancellationException::class.java) { direct.openLatest("room-a", 10) }
        assertTrue("legacy source must stay intact after cancellation", legacyFile.exists())
        assertFalse(root.listFiles().orEmpty().any { it.name.contains(".staging-") })

        cipher.failOnEncryptNumber = null
        cipher.failOnDecryptNumber = null
        cipher.failOnDecryptThrowable = IllegalStateException("injected decrypt failure")
        val retried = direct.openLatest("room-a", 10) as HistoryLoad.Loaded
        assertFalse(retried.migrationPending)
        assertEquals(listOf("m0"), retried.messages.map { it.id })
        assertEquals("photo", retried.messages.single().imageBase64)
        assertFalse(legacyFile.exists())
    }

    @Test
    fun `openLatest clears only a committed legacy source owned by the same room`() {
        val cipher = TestCipher()
        val direct = bounded(cipher)
        assertTrue(store(cipher).save("room-a", listOf(message(0, isMine = false))))

        val owned = File(root, "history-${digest("room-a")}.enc")
        writeLegacy("room-a", emptyList(), cipher, file = owned)
        val otherRoom = File(root, "history-${digest("room-other")}.enc")
        writeLegacy("room-other", emptyList(), cipher, file = otherRoom)

        val loaded = direct.openLatest("room-a", 10) as HistoryLoad.Loaded
        assertEquals(listOf("m0"), loaded.messages.map { it.id })
        assertFalse(owned.exists())
        assertTrue(otherRoom.exists())
    }
}
