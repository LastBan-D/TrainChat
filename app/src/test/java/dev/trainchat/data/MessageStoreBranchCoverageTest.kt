package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.PendingChanges
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.CancellationException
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

class MessageStoreBranchCoverageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val legacyFile get() = File(folder.root, "history.enc")
    private val roomDirectory get() = File(folder.root, "chat-history")

    @Before
    fun setUp() {
        DiagnosticsLog.clear()
        updateSaveThrottle(last = 0L, suppressed = 0)
    }

    @After
    fun tearDown() {
        DiagnosticsLog.clear()
        updateSaveThrottle(last = 0L, suppressed = 0)
    }

    private fun message(
        id: String,
        isMine: Boolean = false,
        status: MessageStatus = MessageStatus.Delivered,
        sentAt: Long = 1_000L,
        senderId: String? = "peer",
    ) = ChatMessage(
        id = id,
        text = "text $id",
        sentAtMillis = sentAt,
        isMine = isMine,
        status = status,
        senderId = senderId,
    )

    private class FakeCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var failEncrypt = false
        var failManifestEncryptWith: Throwable? = null
        var failDecryptWith: Throwable? = null
        var legacyFormat = false
        var encryptCalls = 0

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            if (failEncrypt) throw AEADBadTagException("injected encrypt failure")
            if (failManifestEncryptWith != null && plain.toString(Charsets.UTF_8).contains("\"x\":[")) {
                throw failManifestEncryptWith!!
            }
            return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }

        override fun decrypt(bytes: ByteArray): ByteArray {
            failDecryptWith?.let { throw it }
            if (bytes.isEmpty() || bytes[0] != key) throw AEADBadTagException("bad ciphertext")
            return bytes.copyOfRange(1, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = legacyFormat

        override fun resetKey() = Unit
    }

    private fun store(
        cipher: FakeCipher = FakeCipher(),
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

    private fun roomManifestFile(room: String): File = File(File(roomDirectory, "room-${digest(room)}"), "manifest.enc")

    private fun seedBounded(room: String, messages: List<ChatMessage>): FakeCipher {
        val cipher = FakeCipher()
        assertTrue(store(cipher, boundedDir = roomDirectory).save(room, messages))
        return cipher
    }

    @Suppress("NestedBlockDepth")
    private fun updateSaveThrottle(last: Long?, suppressed: Int?) {
        val classes = listOfNotNull(
            EncryptedMessageStore::class.java,
            runCatching { Class.forName("dev.trainchat.data.EncryptedMessageStore\$Companion") }.getOrNull(),
        )
        var foundInstance = false
        for (clazz in classes) {
            val instance = runCatching {
                clazz.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null)
            }.getOrNull()
            for (field in clazz.declaredFields) {
                val targetValue: Any? = when (field.name) {
                    "lastSaveErrorLogAt" -> last
                    "suppressedSaveErrors" -> suppressed
                    else -> null
                }
                if (targetValue != null) {
                    field.isAccessible = true
                    val isStatic = java.lang.reflect.Modifier.isStatic(field.modifiers)
                    val target = if (isStatic) null else instance
                    if (isStatic || target != null) {
                        foundInstance = true
                        when (field.type) {
                            Long::class.javaPrimitiveType -> field.setLong(target, (targetValue as? Long) ?: 0L)
                            Int::class.javaPrimitiveType -> field.setInt(target, (targetValue as? Int) ?: 0)
                        }
                    }
                }
            }
        }
        check(foundInstance) { "save failure throttle fields were not found" }
    }

    @Test
    fun `readHistory handles custom read and decrypt errors short input and loaded callbacks`() {
        var decryptCalled = false
        var readErrorType: Throwable? = null
        val onReadError: (Throwable) -> HistoryLoad = { error ->
            readErrorType = error
            HistoryLoad.Empty
        }
        val readFailure = readHistory(
            roomId = "room-a",
            readBytes = { throw IOException("disk read failed") },
            decrypt = {
                decryptCalled = true
                error("decrypt must not be called")
            },
            onReadError = onReadError,
        )
        assertEquals(HistoryLoad.Empty, readFailure)
        assertTrue(readErrorType is IOException)
        assertFalse(decryptCalled)

        val shortResult = readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(3) },
            decrypt = {
                decryptCalled = true
                byteArrayOf()
            },
        )
        assertEquals(HistoryLoad.Empty, shortResult)
        assertFalse("short files must not be decrypted", decryptCalled)

        var decryptErrorType: Throwable? = null
        val decryptFailure = readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(EncryptedFileFormat.LEGACY_MIN_BYTES + 4) },
            decrypt = { throw IOException("decrypt failed") },
            onDecryptError = { error ->
                decryptErrorType = error
                HistoryLoad.Empty
            },
        )
        assertEquals(HistoryLoad.Empty, decryptFailure)
        assertTrue(decryptErrorType is IOException)

        val messages = listOf(message("a"), message("b", isMine = true, status = MessageStatus.Sent))
        val plain = encodeHistory("room-a", messages)
        val raw = ByteArray(EncryptedFileFormat.LEGACY_MIN_BYTES + 16) { 7 }
        var callbackBytes: ByteArray? = null
        var callbackMessages: List<ChatMessage>? = null
        val loaded = readHistory(
            roomId = "room-a",
            readBytes = { raw },
            decrypt = { plain },
            onLoaded = { bytes, loadedMessages ->
                callbackBytes = bytes
                callbackMessages = loadedMessages
            },
        )
        assertEquals(HistoryLoad.Loaded(messages), loaded)
        assertTrue(raw.contentEquals(callbackBytes))
        assertEquals(messages, callbackMessages)

        var emptyCallback = false
        val wrongRoom = readHistory(
            roomId = "room-b",
            readBytes = { raw },
            decrypt = { plain },
            onLoaded = { _, _ -> emptyCallback = true },
        )
        assertEquals(HistoryLoad.Empty, wrongRoom)
        assertFalse("non-loaded results must not invoke onLoaded", emptyCallback)
    }

    @Test
    fun `readHistory rethrows cancellation from reading and decrypting`() {
        assertThrows(CancellationException::class.java) {
            readHistory(
                roomId = "room-a",
                readBytes = { throw CancellationException("read cancelled") },
                decrypt = { error("not reached") },
            )
        }
        assertThrows(CancellationException::class.java) {
            readHistory(
                roomId = "room-a",
                readBytes = { ByteArray(EncryptedFileFormat.LEGACY_MIN_BYTES + 2) },
                decrypt = { throw CancellationException("decrypt cancelled") },
            )
        }
    }

    @Test
    fun `bounded openRoom handles unsupported out of memory and cancellation then recovers`() {
        val cipher = seedBounded("room-a", listOf(message("m0")))
        val manifestFile = roomManifestFile("room-a")
        val original = manifestFile.readBytes()

        manifestFile.writeBytes(cipher.encrypt("""{"v":99,"r":"room-a"}""".toByteArray(Charsets.UTF_8)))
        val unsupported = store(cipher, boundedDir = roomDirectory).openRoom("room-a", 10)
        assertEquals(HistoryLoad.Unsupported(99), unsupported)

        manifestFile.writeBytes(original)
        cipher.failDecryptWith = OutOfMemoryError("injected")
        assertEquals(
            HistoryLoad.Error,
            store(cipher, boundedDir = roomDirectory).openRoom("room-a", 10),
        )

        cipher.failDecryptWith = CancellationException("cancelled")
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).openRoom("room-a", 10)
        }
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).loadOutcome("room-a")
        }

        cipher.failDecryptWith = null
        val recovered = store(cipher, boundedDir = roomDirectory).openRoom("room-a", 10) as HistoryLoad.Loaded
        assertEquals(listOf("m0"), recovered.messages.map { it.id })
    }

    @Test
    fun `bounded loadOlder reports unsupported and generic errors and rethrows cancellation`() {
        val cipher = seedBounded("room-a", listOf(message("m0"), message("m1")))
        val manifestFile = roomManifestFile("room-a")
        val original = manifestFile.readBytes()
        manifestFile.writeBytes(cipher.encrypt("""{"v":99,"r":"room-a"}""".toByteArray(Charsets.UTF_8)))
        assertEquals(
            HistoryLoad.Unsupported(99),
            store(cipher, boundedDir = roomDirectory).loadOlder("room-a", 10L, 10),
        )

        manifestFile.writeBytes(original)
        val loaded = store(cipher, boundedDir = roomDirectory).loadOlder("room-a", 10L, 10) as HistoryLoad.Loaded
        assertEquals(listOf("m0", "m1"), loaded.messages.map { it.id })

        cipher.failDecryptWith = IllegalStateException("broken read")
        DiagnosticsLog.clear()
        assertEquals(
            HistoryLoad.Error,
            store(cipher, boundedDir = roomDirectory).loadOlder("room-a", 10L, 10),
        )
        assertTrue(DiagnosticsLog.asText().contains("предыдущую страницу"))

        cipher.failDecryptWith = CancellationException("cancelled")
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).loadOlder("room-a", 10L, 10)
        }
    }

    @Test
    fun `bounded mutation failures return false log diagnostics and keep committed data`() {
        val cipher = seedBounded("room-a", listOf(message("m0")))
        val boundedStore = store(cipher, boundedDir = roomDirectory)
        cipher.failManifestEncryptWith = IOException("commit failed")

        updateSaveThrottle(last = 0L, suppressed = 0)
        DiagnosticsLog.clear()
        assertFalse(boundedStore.save("room-a", listOf(message("new"))))
        assertTrue(DiagnosticsLog.asText().contains("bounded room commit failed"))

        updateSaveThrottle(last = 0L, suppressed = 0)
        DiagnosticsLog.clear()
        assertFalse(boundedStore.upsertMessages("room-a", listOf(message("m1"))))
        assertTrue(DiagnosticsLog.asText().contains("bounded record commit failed"))

        updateSaveThrottle(last = 0L, suppressed = 0)
        DiagnosticsLog.clear()
        assertFalse(boundedStore.deleteMessages("room-a", setOf("m0")))
        assertTrue(DiagnosticsLog.asText().contains("bounded delete failed"))

        assertFalse(boundedStore.markAllRead("room-a"))
        assertFalse(boundedStore.markRead("room-a", setOf("m0")))

        cipher.failManifestEncryptWith = null
        val loaded = store(cipher, boundedDir = roomDirectory).load("room-a")
        assertEquals(listOf("m0"), loaded.map { it.id })
        assertEquals(MessageStatus.Delivered, loaded.single().status)
    }

    @Test
    fun `bounded mutations rethrow cancellation from manifest commits`() {
        val cipher = seedBounded("room-a", listOf(message("m0")))
        val boundedStore = store(cipher, boundedDir = roomDirectory)
        cipher.failManifestEncryptWith = CancellationException("cancelled")

        assertThrows(CancellationException::class.java) {
            boundedStore.save("room-a", listOf(message("new")))
        }
        assertThrows(CancellationException::class.java) {
            boundedStore.upsertMessages("room-a", listOf(message("m1")))
        }
        assertThrows(CancellationException::class.java) {
            boundedStore.deleteMessages("room-a", setOf("m0"))
        }
        assertThrows(CancellationException::class.java) {
            boundedStore.markAllRead("room-a")
        }
        assertThrows(CancellationException::class.java) {
            boundedStore.markRead("room-a", setOf("m0"))
        }

        cipher.failManifestEncryptWith = null
        val loaded = store(cipher, boundedDir = roomDirectory).load("room-a")
        assertEquals(listOf("m0"), loaded.map { it.id })
        assertEquals(MessageStatus.Delivered, loaded.single().status)
    }

    @Test
    fun `bounded query wrappers return safe fallbacks or rethrow cancellation on read failures`() {
        val cipher = seedBounded("room-a", listOf(message("m0")))

        cipher.failDecryptWith = IllegalStateException("broken read")
        val failing = store(cipher, boundedDir = roomDirectory)
        assertNull(failing.findById("room-a", "m0"))
        assertEquals(emptyList<ChatMessage>(), failing.findRetryableMine("room-a", 0L))
        assertEquals(emptyList<Pair<String, String>>(), failing.findReadReceiptTargets("room-a"))
        assertNull(failing.unreadCount("room-a"))
        assertNull(failing.unreadIncompleteCount("room-a"))
        assertFalse(failing.markAllRead("room-a"))
        assertFalse(failing.markRead("room-a", setOf("m0")))

        cipher.failDecryptWith = CancellationException("cancelled")
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).findById("room-a", "m0")
        }
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).findRetryableMine("room-a", 0L)
        }
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).findReadReceiptTargets("room-a")
        }
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).markAllRead("room-a")
        }
        assertThrows(CancellationException::class.java) {
            store(cipher, boundedDir = roomDirectory).markRead("room-a", setOf("m0"))
        }
        assertNull(
            "unreadCount catches any Exception and reports unavailable metadata",
            store(cipher, boundedDir = roomDirectory).unreadCount("room-a"),
        )
        assertNull(
            "unreadIncompleteCount catches any Exception and reports unavailable metadata",
            store(cipher, boundedDir = roomDirectory).unreadIncompleteCount("room-a"),
        )
    }

    @Test
    fun `pending overlay stored for another room is ignored and left untouched`() {
        val cipher = FakeCipher()
        val writer = store(cipher, boundedDir = roomDirectory)
        assertTrue(writer.savePending("room-a", listOf(message("p1"))))
        val source = File(roomDirectory, "history-${digest("room-a")}.pending.enc")
        assertTrue(source.isFile)
        val other = File(roomDirectory, "history-${digest("room-b")}.pending.enc")
        source.copyTo(other)

        val reopened = store(cipher, boundedDir = roomDirectory)
        assertEquals(PendingChanges(), reopened.loadPendingChanges("room-b"))
        assertEquals(emptyList<ChatMessage>(), reopened.loadPending("room-b"))
        assertTrue(other.isFile)
        val own = reopened.loadPendingChanges("room-a")
        assertEquals(listOf("p1"), own?.messages?.map { it.id })
    }

    @Test
    fun `save and savePending fail cleanly when the target parent cannot be created`() {
        val blocker = File(folder.root, "blocker").apply { writeText("not a directory") }
        val cipher = FakeCipher()
        DiagnosticsLog.clear()
        updateSaveThrottle(last = 0L, suppressed = 0)

        val nonBounded = store(cipher, readBytes = { ByteArray(0) })
        assertTrue(
            "reading a missing file stays empty",
            nonBounded.loadOutcome("room-a") == HistoryLoad.Empty,
        )

        val blockedFile = File(File(blocker, "nested"), "history.enc")
        val blockedStore = EncryptedMessageStore(
            file = blockedFile,
            cipher = cipher,
            readBytes = { ByteArray(0) },
        )
        assertFalse(blockedStore.save("room-a", listOf(message("a"))))
        assertTrue(DiagnosticsLog.asText().contains("не удалось создать каталог истории"))

        DiagnosticsLog.clear()
        updateSaveThrottle(last = 0L, suppressed = 0)
        val blockedPending = store(cipher, boundedDir = File(blocker, "nested"))
        assertFalse(blockedPending.savePending("room-a", listOf(message("p"))))
        assertTrue(DiagnosticsLog.asText().contains("не удалось создать каталог истории"))
        assertFalse(File(blocker, "nested").exists())
    }

    @Test
    fun `save failure diagnostics include suppressed repeats after the interval`() {
        val cipher = FakeCipher().apply { failEncrypt = true }
        val failing = store(cipher)
        DiagnosticsLog.clear()
        updateSaveThrottle(last = 0L, suppressed = 0)

        assertFalse(failing.save("room-a", listOf(message("a"))))
        assertFalse(failing.save("room-a", listOf(message("a"))))
        assertFalse(failing.save("room-a", listOf(message("a"))))

        val afterThrottle = DiagnosticsLog.asText()
        assertTrue(afterThrottle.contains("AEADBadTagException"))
        assertFalse(afterThrottle.contains("подавлено повторов"))

        updateSaveThrottle(last = 0L, suppressed = null)
        assertFalse(failing.save("room-a", listOf(message("a"))))
        assertTrue(DiagnosticsLog.asText().contains("подавлено повторов: 2"))
    }

    @Test
    fun `legacy format rewrite keeps non bounded data readable after reopen`() {
        val cipher = FakeCipher().apply { legacyFormat = true }
        val messages = listOf(message("legacy"))
        val encrypted = cipher.encrypt(encodeHistory("room-a", messages))
        legacyFile.writeBytes(encrypted)
        val encryptsBefore = cipher.encryptCalls

        val outcome = store(cipher).loadOutcome("room-a")

        assertEquals(HistoryLoad.Loaded(messages), outcome)
        assertEquals(encryptsBefore + 1, cipher.encryptCalls)
        assertEquals(messages, store(cipher).load("room-a"))
    }
}
