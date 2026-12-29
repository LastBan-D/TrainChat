package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.PendingDeleteIntent
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.File
import java.security.MessageDigest
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MessageStoreCoverageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val legacyFile get() = File(folder.root, "history.enc")
    private val roomDirectory get() = File(folder.root, "chat-history")

    @Before
    fun setUp() {
        DiagnosticsLog.clear()
    }

    @After
    fun tearDown() {
        DiagnosticsLog.clear()
        folder.root.deleteRecursively()
    }

    private fun message(
        id: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        sentAt: Long = 1_000L,
        senderId: String? = "peer",
        recipientKey: String? = null,
        isSystem: Boolean = false,
        imagePending: Boolean = false,
        imageBase64: String? = null,
    ) = ChatMessage(
        id = id,
        text = "text $id",
        sentAtMillis = sentAt,
        isMine = isMine,
        status = status,
        senderId = senderId,
        recipientKey = recipientKey,
        isSystem = isSystem,
        imagePending = imagePending,
        imageBase64 = imageBase64,
    )

    private class FakeCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var failDecryptWith: Throwable? = null
        var failEncrypt = false
        var legacyFormat = false
        var resetKeyCalls = 0
        var encryptCalls = 0
        var decryptCalls = 0

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            if (failEncrypt) throw AEADBadTagException("injected encrypt failure")
            return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }

        override fun decrypt(bytes: ByteArray): ByteArray {
            decryptCalls++
            failDecryptWith?.let { throw it }
            if (bytes.isEmpty() || bytes[0] != key) throw AEADBadTagException("bad ciphertext")
            return bytes.copyOfRange(1, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = legacyFormat

        override fun resetKey() {
            resetKeyCalls += 1
        }
    }

    private fun store(
        cipher: HistoryFileCipher = FakeCipher(),
        boundedDir: File? = null,
        readBytes: () -> ByteArray = { legacyFile.readBytes() },
        listFiles: (File) -> Array<File>? = { it.listFiles() },
        writer: AtomicFileWriter = AtomicFileWriter(),
    ) = EncryptedMessageStore(
        file = legacyFile,
        cipher = cipher,
        readBytes = readBytes,
        roomDirectory = boundedDir,
        listFiles = listFiles,
        writer = writer,
    )

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    @Test
    fun `non bounded store supports openRoom findById and returns null unread metadata`() {
        val messages = listOf(message("a"), message("b", isMine = true, status = MessageStatus.Sent))
        val store = store()
        assertTrue(store.save("room-a", messages))

        assertEquals(HistoryLoad.Loaded(messages), store.openRoom("room-a", 10))
        assertEquals(HistoryLoad.Empty, store.loadOlder("room-a", 10L, 10))
        assertEquals(message("a"), store.findById("room-a", "a"))
        assertNull(store.findById("room-a", "missing"))
        assertNull(store.unreadCount("room-a"))
        assertNull(store.unreadIncompleteCount("room-a"))
    }

    @Test
    fun `non bounded legacy format is rewritten in place on load`() {
        val cipher = FakeCipher().apply { legacyFormat = true }
        val messages = listOf(message("legacy"))
        legacyFile.writeBytes(cipher.encrypt(json.encodeToString(encodeStored("room-a", messages)).toByteArray(Charsets.UTF_8)))
        val encryptsBefore = cipher.encryptCalls

        val loaded = store(cipher).loadOutcome("room-a")

        assertEquals(HistoryLoad.Loaded(messages), loaded)
        assertEquals("legacy file was rewritten", encryptsBefore + 1, cipher.encryptCalls)
        assertTrue(legacyFile.exists())
    }

    @Test
    fun `short encrypted payload is quarantined as corrupt`() {
        val cipher = FakeCipher()
        val short = cipher.encrypt("abc".toByteArray(Charsets.UTF_8))
        legacyFile.writeBytes(short)

        assertEquals(HistoryLoad.Error, store(cipher).loadOutcome("room-a"))
        assertFalse(legacyFile.exists())
        assertTrue(short.contentEquals(File(folder.root, "history.enc.bak").readBytes()))
    }

    @Test
    fun `encrypted non array garbage is quarantined as corrupt`() {
        val cipher = FakeCipher()
        val garbage = "\"plain-string-that-is-not-a-valid-history-object\""
        val encrypted = cipher.encrypt(garbage.toByteArray(Charsets.UTF_8))
        assertTrue(encrypted.size >= EncryptedFileFormat.LEGACY_MIN_BYTES)
        legacyFile.writeBytes(encrypted)

        assertEquals(HistoryLoad.Error, store(cipher).loadOutcome("room-a"))
        assertTrue(File(folder.root, "history.enc.bak").exists())
    }

    @Test
    fun `encrypted legacy message array belongs to no room and stays untouched`() {
        val cipher = FakeCipher()
        val legacy = """[{"id":"old","text":"2.3.1","sentAtMillis":1}]""".toByteArray(Charsets.UTF_8)
        val bytes = cipher.encrypt(legacy)
        legacyFile.writeBytes(bytes)

        assertEquals(HistoryLoad.Empty, store(cipher).loadOutcome("room-a"))
        assertTrue(bytes.contentEquals(legacyFile.readBytes()))
        assertFalse(File(folder.root, "history.enc.bak").exists())
    }

    @Test
    fun `recoverable tmp copy restores a missing primary history file`() {
        val cipher = FakeCipher()
        val messages = listOf(message("tmp-only"))
        val store = store(cipher)
        assertTrue(store.save("room-a", messages))
        val tmp = File(folder.root, "history.enc.tmp")
        assertTrue(legacyFile.renameTo(tmp))

        assertEquals(HistoryLoad.Loaded(messages), store(cipher).loadOutcome("room-a"))
        assertFalse(tmp.exists())
        assertTrue(legacyFile.exists())
    }

    @Test
    fun `corrupt primary history recovers from tmp copy after reading primary through seam`() {
        val cipher = FakeCipher()
        val messages = listOf(message("recovered"))
        assertTrue(store(cipher).save("room-a", messages))
        val goodBytes = legacyFile.readBytes()
        val tmp = File(folder.root, "history.enc.tmp")
        tmp.writeBytes(goodBytes)
        legacyFile.writeBytes(byteArrayOf(1, 2, 3))

        var primaryReads = 0
        val store = store(cipher, readBytes = {
            primaryReads += 1
            legacyFile.readBytes()
        })

        assertEquals(HistoryLoad.Loaded(messages), store.loadOutcome("room-a"))
        assertEquals(1, primaryReads)
        assertFalse(tmp.exists())
        assertTrue(goodBytes.contentEquals(legacyFile.readBytes()))
    }

    @Test
    fun `pending changes with only tmp write sidecar return empty`() {
        val cipher = FakeCipher()
        val store = store(cipher)
        assertTrue(store.savePending("room-a", listOf(message("p1"))))
        val sidecar = File(folder.root, "history-${digest("room-a")}.pending.enc.tmp.write")
        assertTrue(File(folder.root, "history-${digest("room-a")}.pending.enc").renameTo(sidecar))

        assertEquals(emptyList<ChatMessage>(), store.loadPending("room-a"))
        assertTrue(sidecar.exists())
    }

    @Test
    fun `pending changes recover from tmp copy`() {
        val cipher = FakeCipher()
        val messages = listOf(message("pending-tmp"))
        val store = store(cipher)
        assertTrue(store.savePending("room-a", messages))
        val pending = File(folder.root, "history-${digest("room-a")}.pending.enc")
        val tmp = File(folder.root, pending.name + ".tmp")
        assertTrue(pending.renameTo(tmp))

        assertEquals(messages, store.loadPending("room-a"))
        assertFalse(tmp.exists())
        assertTrue(pending.exists())
    }

    @Test
    fun `pending changes of another room return empty`() {
        val store = store()
        assertTrue(store.savePending("room-a", listOf(message("p1"))))

        assertEquals(dev.trainchat.chat.PendingChanges(), store.loadPendingChanges("room-b"))
        assertEquals(emptyList<ChatMessage>(), store.loadPending("room-b"))
    }

    @Test
    fun `truncated pending file returns null and logs a read failure`() {
        val cipher = FakeCipher()
        File(folder.root, "history-${digest("room-a")}.pending.enc")
            .writeBytes(cipher.encrypt("short".toByteArray(Charsets.UTF_8)))

        assertNull(store(cipher).loadPendingChanges("room-a"))
        assertTrue(DiagnosticsLog.asText().contains("ожидающие записи"))
    }

    @Test
    fun `invalid pending json returns null`() {
        val cipher = FakeCipher()
        val invalid = "\"not-an-object-but-long-enough-to-reach-pending-json-decoding\""
        val encrypted = cipher.encrypt(invalid.toByteArray(Charsets.UTF_8))
        assertTrue(encrypted.size >= EncryptedFileFormat.LEGACY_MIN_BYTES)
        File(folder.root, "history-${digest("room-a")}.pending.enc")
            .writeBytes(encrypted)

        assertNull(store(cipher).loadPending("room-a"))
        assertTrue(File(folder.root, "history-${digest("room-a")}.pending.enc.bak").exists())
    }

    @Test
    fun `pending changes roundtrip all fields including readIds`() {
        val store = store()
        val messages = listOf(message("p1"))
        val changes = dev.trainchat.chat.PendingChanges(
            messages = messages,
            deletedIds = setOf("d1", "d2"),
            markAllRead = true,
            readIds = setOf("r1"),
        )

        assertTrue(store.savePendingChanges("room-a", changes))

        assertEquals(changes, store.loadPendingChanges("room-a"))
    }

    @Test
    fun `clear pending fails when the pending file cannot be deleted`() {
        val store = store()
        val pendingDir = File(folder.root, "history-${digest("room-a")}.pending.enc")
        assertTrue(pendingDir.mkdirs())
        File(pendingDir, "keep").writeText("keep")

        assertFalse(store.clearPending("room-a"))
        assertTrue(pendingDir.exists())
    }

    @Test
    fun `failedRooms short circuit bounded mutations and queries`() {
        assertTrue(store(FakeCipher(), boundedDir = roomDirectory).save("room-a", listOf(message("seed"))))
        val cipher = FakeCipher().apply { failDecryptWith = IllegalStateException("read failure") }
        val store = store(cipher, boundedDir = roomDirectory)

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        cipher.failDecryptWith = null
        val reads = cipher.decryptCalls
        assertTrue(reads > 0)
        assertFalse(store.save("room-a", listOf(message("new"))))
        assertFalse(store.upsertMessages("room-a", listOf(message("new"))))
        assertFalse(store.deleteMessages("room-a", setOf("old")))
        assertFalse(store.markAllRead("room-a"))
        assertFalse(store.markRead("room-a", setOf("old")))
        assertNull(store.findById("room-a", "old"))
        assertEquals(emptyList<ChatMessage>(), store.findRetryableMine("room-a", 0L))
        assertEquals(emptyList<Pair<String, String>>(), store.findReadReceiptTargets("room-a"))
        assertNull(store.unreadCount("room-a"))
        assertNull(store.unreadIncompleteCount("room-a"))
        assertEquals(reads, cipher.decryptCalls)
        assertEquals(0, cipher.encryptCalls)
        assertEquals(listOf(message("seed")), store.load("room-a"))
        assertTrue(cipher.decryptCalls > reads)
    }

    @Test
    fun `lost key exception in bounded store triggers key reset on clear`() {
        assertTrue(store(FakeCipher(), boundedDir = roomDirectory).save("room-a", listOf(message("seed"))))
        val cipher = FakeCipher().apply { failDecryptWith = UnrecoverableKeyException("key invalidated") }
        val store = store(cipher, boundedDir = roomDirectory)

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        assertEquals(0, cipher.resetKeyCalls)
        assertTrue(store.clear())
        assertEquals(1, cipher.resetKeyCalls)
    }

    @Test
    fun `out of memory error while reading bounded history is reported as error`() {
        assertTrue(store(FakeCipher(), boundedDir = roomDirectory).save("room-a", listOf(message("seed"))))
        val cipher = FakeCipher().apply { failDecryptWith = OutOfMemoryError("injected") }
        val store = store(cipher, boundedDir = roomDirectory)

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        assertFalse(store.save("room-a", listOf(message("new"))))
    }

    @Test
    fun `non bounded upsert merges existing rows and appends new ones`() {
        val store = store()
        assertTrue(store.save("room-a", listOf(message("a"), message("b"))))

        assertTrue(store.upsertMessages("room-a", listOf(message("a").copy(text = "updated"), message("c"))))

        val loaded = store.load("room-a")
        assertEquals(listOf("a", "b", "c"), loaded.map { it.id })
        assertEquals("updated", loaded.first().text)
    }

    @Test
    fun `non bounded delete removes selected messages`() {
        val store = store()
        assertTrue(store.save("room-a", listOf(message("a"), message("b"))))

        assertTrue(store.deleteMessages("room-a", setOf("a")))

        assertEquals(listOf("b"), store.load("room-a").map { it.id })
    }

    @Test
    fun `pending delete intent survives reopen and is removed only after local commit`() {
        val cipher = FakeCipher()
        val store = store(cipher, boundedDir = roomDirectory)
        val intent = PendingDeleteIntent(
            roomId = "room-a",
            messageId = "message-1",
            recipientKey = "guest-a|signing-key",
            signingRoomId = "full-room-signing-id",
        )

        assertTrue(store.rememberPendingDelete(intent))
        val intentFile = roomDirectory.listFiles().orEmpty().single { it.name.startsWith("delete-intent-") }
        assertFalse(intentFile.name.contains(intent.messageId))
        assertEquals(listOf(intent), store(cipher, boundedDir = roomDirectory).pendingDeleteIntents())
        assertTrue(store.completePendingDelete(intent))
        assertEquals(emptyList<PendingDeleteIntent>(), store(cipher, boundedDir = roomDirectory).pendingDeleteIntents())
    }

    @Test
    fun `delete outbox preserves original ownership on duplicate and conflicting operations`() {
        val store = store()
        val intent = PendingDeleteIntent("room-a", "message-1", "original-peer", "signing-room")
        val conflict = intent.copy(recipientKey = "replacement-peer")

        assertTrue(store.completePendingDelete(intent))
        assertTrue(store.rememberPendingDelete(intent))
        assertTrue(store.rememberPendingDelete(intent))
        assertFalse(store.rememberPendingDelete(conflict))
        assertFalse(store.completePendingDelete(conflict))
        assertEquals(listOf(intent), store.pendingDeleteIntents())
        assertTrue(store.completePendingDelete(intent))
    }

    @Test
    fun `delete outbox rejects incomplete records and reports unavailable storage`() {
        val cipher = FakeCipher()
        val store = store(cipher, boundedDir = roomDirectory)
        val intent = PendingDeleteIntent("room-a", "message-1", "original-peer", "signing-room")

        assertEquals(emptyList<PendingDeleteIntent>(), store.pendingDeleteIntents())
        for (invalid in listOf(
            intent.copy(roomId = ""),
            intent.copy(messageId = ""),
            intent.copy(recipientKey = ""),
            intent.copy(signingRoomId = ""),
        )) {
            assertFalse(store.rememberPendingDelete(invalid))
        }
        cipher.failEncrypt = true
        assertFalse(store.rememberPendingDelete(intent))
        cipher.failEncrypt = false
        assertTrue(store.rememberPendingDelete(intent))
        assertNull(store(cipher, boundedDir = roomDirectory, listFiles = { null }).pendingDeleteIntents())

        cipher.failDecryptWith = IllegalStateException("store unavailable")
        assertNull(store.pendingDeleteIntents())
        assertFalse(store.completePendingDelete(intent))
        cipher.failDecryptWith = null
        assertEquals(listOf(intent), store.pendingDeleteIntents())
    }

    @Test
    fun `corrupt delete does not block a verified operation in another room`() {
        val store = store(boundedDir = roomDirectory)
        val first = PendingDeleteIntent("room-a", "one", "peer", "room-a")
        val second = PendingDeleteIntent("room-b", "two", "peer", "room-b")
        assertTrue(store.rememberPendingDelete(first))
        val bad = roomDirectory.listFiles()!!.single()
        bad.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(store.rememberPendingDelete(second))
        assertEquals(listOf(second), store.pendingDeleteIntents())
        assertTrue(store.completePendingDelete(second))
        assertNull(store.pendingDeleteIntents())
        assertTrue(roomDirectory.listFiles()!!.single().readBytes().contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `delete outbox refuses to create entries under a regular file`() {
        val directory = folder.newFile("unavailable")
        val store = store(boundedDir = directory)
        val intent = PendingDeleteIntent("room-a", "message-1", "original-peer", "signing-room")

        assertFalse(store.rememberPendingDelete(intent))
        assertNull(store.pendingDeleteIntents())
    }

    @Test
    fun `delete outbox propagates cancellation without dropping the durable intent`() {
        val cipher = FakeCipher()
        val store = store(cipher, boundedDir = roomDirectory)
        val intent = PendingDeleteIntent("room-a", "message-1", "original-peer", "signing-room")
        assertTrue(store.rememberPendingDelete(intent))

        cipher.failDecryptWith = CancellationException("cancelled")
        assertThrows(CancellationException::class.java) { store.rememberPendingDelete(intent) }
        assertThrows(CancellationException::class.java) { store.pendingDeleteIntents() }
        assertThrows(CancellationException::class.java) { store.completePendingDelete(intent) }
        cipher.failDecryptWith = null
        assertEquals(listOf(intent), store.pendingDeleteIntents())
    }

    @Test
    fun `delete outbox recovers staging copy and rejects corrupt or misbound records`() {
        val cipher = FakeCipher()
        val store = store(cipher, boundedDir = roomDirectory)
        val intent = PendingDeleteIntent("room-a", "message-1", "original-peer", "signing-room")
        assertTrue(store.rememberPendingDelete(intent))
        val target = roomDirectory.listFiles().orEmpty().single()
        val staged = File(roomDirectory, "${target.name}.tmp")
        assertTrue(target.renameTo(staged))
        assertEquals(listOf(intent), store.pendingDeleteIntents())
        assertFalse(staged.exists())

        val record = mapOf(
            "roomId" to intent.roomId,
            "messageId" to intent.messageId,
            "recipientKey" to intent.recipientKey,
            "signingRoomId" to intent.signingRoomId,
        )
        for (invalid in listOf(
            "{",
            json.encodeToString(record).dropLast(1) + ""","schemaVersion":2}""",
            json.encodeToString(record + ("messageId" to "wrong-id")),
        )) {
            target.writeBytes(cipher.encryptArtifact(target.name, invalid.toByteArray()))
            assertNull(store.pendingDeleteIntents())
            assertTrue(File(roomDirectory, "${target.name}.bak").delete())
        }
    }

    @Test
    fun `key reset clears pending deletes and their sidecars`() {
        val cipher = FakeCipher()
        val store = store(cipher, boundedDir = roomDirectory)
        val intent = PendingDeleteIntent("room-a", "message-1", "original-peer", "signing-room")
        assertTrue(store.save("room-a", listOf(message("seed"))))
        assertTrue(store.rememberPendingDelete(intent))
        val target = roomDirectory.listFiles().orEmpty().single { it.name.startsWith("delete-intent-") }
        val staged = File(roomDirectory, "${target.name}.tmp")
        target.copyTo(staged)

        cipher.failDecryptWith = UnrecoverableKeyException("key invalidated")
        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        assertTrue(store.clear())
        assertEquals(1, cipher.resetKeyCalls)
        assertFalse(target.exists())
        assertFalse(staged.exists())
        assertEquals(emptyList<PendingDeleteIntent>(), store.pendingDeleteIntents())
    }

    @Test
    fun `non bounded mark all read skips mine system incomplete and already read`() {
        val store = store()
        val messages = listOf(
            message("incoming", status = MessageStatus.Delivered),
            message("mine", isMine = true, status = MessageStatus.Delivered),
            message("system", isSystem = true, status = MessageStatus.Delivered),
            message("incomplete", imagePending = true, status = MessageStatus.Delivered),
            message("already", status = MessageStatus.Read),
        )
        assertTrue(store.save("room-a", messages))

        assertTrue(store.markAllRead("room-a"))
        val loaded = store.load("room-a")
        assertEquals(MessageStatus.Read, loaded.first { it.id == "incoming" }.status)
        assertEquals(messages.drop(1), loaded.drop(1))
    }

    @Test
    fun `non bounded mark read skips ineligible messages and handles empty ids`() {
        val cipher = FakeCipher()
        val store = store(cipher)
        val messages = listOf(
            message("incoming", status = MessageStatus.Delivered),
            message("mine", isMine = true, status = MessageStatus.Delivered),
            message("system", isSystem = true, status = MessageStatus.Delivered),
            message("incomplete", imagePending = true, status = MessageStatus.Delivered),
            message("already", status = MessageStatus.Read),
        )
        assertTrue(store.save("room-a", messages))
        val encryptsBefore = cipher.encryptCalls
        assertTrue("empty id set needs no write", store.markRead("room-a", emptySet()))
        assertEquals(encryptsBefore, cipher.encryptCalls)

        assertTrue(store.markRead("room-a", messages.map { it.id }.toSet()))
        assertEquals(encryptsBefore + 1, cipher.encryptCalls)

        val loaded = store.load("room-a")
        assertEquals(MessageStatus.Read, loaded.first { it.id == "incoming" }.status)
        assertEquals(messages.drop(1), loaded.drop(1))
    }

    @Test
    fun `non bounded findRetryableMine honors time cutoff and recipient key`() {
        val store = store()
        val oldOtherRecipient = message("old-other", isMine = true, status = MessageStatus.Failed, sentAt = 100L, recipientKey = "peer-2")
        val oldMatchingRecipient = message("old-match", isMine = true, status = MessageStatus.Sent, sentAt = 100L, recipientKey = "peer-1")
        val recent = message("recent", isMine = true, status = MessageStatus.Delivered, sentAt = 2_000L, recipientKey = null)
        val read = message("read", isMine = true, status = MessageStatus.Read, sentAt = 2_000L, recipientKey = "peer-1")
        val incoming = message("incoming", status = MessageStatus.Failed, sentAt = 2_000L, recipientKey = "peer-1")
        assertTrue(store.save("room-a", listOf(oldOtherRecipient, oldMatchingRecipient, recent, read, incoming)))

        assertEquals(
            listOf("old-match", "recent"),
            store.findRetryableMine("room-a", sinceMillis = 1_000L, recipientKey = "peer-1").map { it.id },
        )
        assertEquals(
            listOf("recent"),
            store.findRetryableMine("room-a", sinceMillis = 1_000L, recipientKey = null).map { it.id },
        )
    }

    @Test
    fun `non bounded findReadReceiptTargets skips blank null sender and incomplete photos`() {
        val store = store()
        val messages = listOf(
            message("with-sender", status = MessageStatus.Read, senderId = "peer-1"),
            message("null-sender", status = MessageStatus.Read, senderId = null),
            message("blank-sender", status = MessageStatus.Read, senderId = "   "),
            message("incomplete", status = MessageStatus.Read, senderId = "peer-2", imagePending = true),
            message("mine", isMine = true, status = MessageStatus.Read, senderId = "me"),
            message("system", status = MessageStatus.Read, senderId = "system", isSystem = true),
            message("delivered", status = MessageStatus.Delivered, senderId = "peer-3"),
        )
        assertTrue(store.save("room-a", messages))

        assertEquals(listOf("with-sender" to "peer-1"), store.findReadReceiptTargets("room-a"))
    }

    @Test
    fun `saveSnapshotMutation refuses to write over unsupported or corrupt history`() {
        val cipher = FakeCipher()
        val future = cipher.encrypt(
            json.encodeToString(encodeStored("room-a", emptyList(), schemaVersion = 77))
                .toByteArray(Charsets.UTF_8),
        )
        legacyFile.writeBytes(future)

        val store = store(cipher)
        assertEquals(HistoryLoad.Unsupported(77), store.loadOutcome("room-a"))
        assertFalse(store.upsertMessages("room-a", listOf(message("new"))))
        assertFalse(store.deleteMessages("room-a", setOf("x")))
        assertFalse(store.markAllRead("room-a"))
        assertFalse(store.markRead("room-a", setOf("x")))
        assertTrue(future.contentEquals(legacyFile.readBytes()))
    }

    @Test
    fun `failed read allows a later successful read and save`() {
        val seed = listOf(message("seed"))
        assertTrue(store().save("room-a", seed))
        var fail = true
        val store = store(readBytes = { if (fail) throw java.io.IOException("disk") else legacyFile.readBytes() })

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        assertFalse(store.save("room-a", listOf(message("blocked"))))

        fail = false
        assertEquals(HistoryLoad.Loaded(seed), store.loadOutcome("room-a"))
        assertTrue(store.save("room-a", listOf(message("ok"))))
        assertEquals(listOf("ok"), store.load("room-a").map { it.id })
    }

    @Test
    fun `clear fails when bounded root cannot be enumerated`() {
        val store = store(
            boundedDir = roomDirectory,
            listFiles = { dir -> if (dir == roomDirectory) null else dir.listFiles() },
        )
        assertTrue(store.save("room-a", listOf(message("a"))))

        assertFalse(store.clear())
        assertEquals(listOf("a"), store.load("room-a").map { it.id })
    }

    @Test
    fun `non bounded retryable and receipt queries return empty after failed read`() {
        assertTrue(store().save("room-a", listOf(message("seed"))))
        val store = store(readBytes = { throw java.io.IOException("disk") })

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        assertEquals(emptyList<ChatMessage>(), store.findRetryableMine("room-a", 0L, "peer"))
        assertEquals(emptyList<Pair<String, String>>(), store.findReadReceiptTargets("room-a"))
    }

    @Test
    fun `pending quarantine without primary returns null pending changes`() {
        File(folder.root, "history-${digest("room-a")}.pending.enc.bak").writeBytes("quarantine".toByteArray())

        assertNull(store().loadPendingChanges("room-a"))
    }

    @Test
    fun `pending save failure reports false and keeps diagnostics`() {
        val cipher = FakeCipher().apply { failEncrypt = true }

        assertFalse(store(cipher).savePending("room-a", listOf(message("p"))))
        assertFalse(File(folder.root, "history-${digest("room-a")}.pending.enc").exists())
        assertTrue(DiagnosticsLog.asText().contains("не удалось сохранить комнату (AEADBadTagException)"))
    }

    @Test
    fun `repeated save failures are throttled in diagnostics`() {
        val cipher = FakeCipher().apply { failEncrypt = true }
        val store = store(cipher)

        for (attempt in 0 until 3) {
            assertFalse(store.save("room-a", listOf(message("m$attempt"))))
        }

        val saveLines = DiagnosticsLog.entries.value.filter { it.contains("не удалось сохранить комнату") }
        assertEquals(1, saveLines.size)
        assertTrue(saveLines.single().contains("AEADBadTagException"))
        assertFalse(saveLines.single().contains("room-a"))
    }

    private fun encodeStored(
        roomId: String,
        messages: List<ChatMessage>,
        schemaVersion: Int = CURRENT_HISTORY_SCHEMA,
    ): StoredHistory = StoredHistory(roomId = roomId, messages = messages, schemaVersion = schemaVersion)
}
