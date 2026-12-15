package dev.trainchat.data

import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageStatus
import dev.trainchat.diag.DiagnosticsLog
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Скоупинг истории по комнате проверяется здесь, на байтах файла:
 * тесты [dev.trainchat.chat.ChatRepositoryTest] используют фейковое
 * хранилище и не заметят, если [EncryptedMessageStore] перестанет
 * проверять roomId.
 *
 * Карантин битого файла проверяется на реальных файлах во временной
 * папке: Android Keystore в JVM недоступен, поэтому шифр подменяется
 * фейком (по образцу RoomHistoryRepositoryTest).
 */
class MessageStoreTest {

    private lateinit var dir: File

    @Before
    fun setUp() {
        DiagnosticsLog.clear()
        dir = Files.createTempDirectory("message-store").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun message(id: String) = ChatMessage(
        id = id,
        text = "текст $id",
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )

    /** Байтовый фейк шифра — по образцу RoomHistoryRepositoryTest.FakeCipher. */
    private class FakeHistoryCipher : HistoryFileCipher {
        private val key: Byte = 0x5A
        var failDecrypt = false
        var transientDecryptFailure: Throwable? = null
        var resetKeyCalls = 0
        var legacyFormat = false
        var encryptCalls = 0

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            return byteArrayOf(key) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        }

        override fun decrypt(bytes: ByteArray): ByteArray {
            transientDecryptFailure?.let { throw it }
            if (failDecrypt || bytes.isEmpty() || bytes[0] != key) {
                throw AEADBadTagException("файл зашифрован другим ключом")
            }
            return bytes.copyOfRange(1, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = legacyFormat

        override fun resetKey() {
            resetKeyCalls += 1
        }
    }

    private fun newStore(
        file: File,
        cipher: HistoryFileCipher = FakeHistoryCipher(),
        rename: (File, File) -> Boolean = AtomicFileWriter.Companion::atomicReplace,
        readBytes: () -> ByteArray = { file.readBytes() },
        roomDirectory: File? = null,
    ) = EncryptedMessageStore(
        file = file,
        cipher = cipher,
        rename = rename,
        readBytes = readBytes,
        roomDirectory = roomDirectory,
    )

    private fun golden(name: String): ByteArray = requireNotNull(javaClass.classLoader?.getResourceAsStream("golden/$name"))
        .use { it.readBytes() }

    @Test
    fun `golden room scoped chat history formats remain readable and future schema is protected`() {
        val legacy = parseHistory("room-golden", golden("chat-history-legacy-room.json"))
        val current = parseHistory("room-golden", golden("chat-history-current.json"))

        assertTrue(legacy is HistoryLoad.Loaded)
        assertTrue(current is HistoryLoad.Loaded)
        assertEquals(HistoryLoad.Empty, parseHistory("another-room", golden("chat-history-current.json")))
        assertEquals(HistoryLoad.Unsupported(77), parseHistory("room-golden", golden("chat-history-future.json")))
        // Формат 2.3.x без roomId нельзя показывать в произвольной комнате.
        assertEquals(HistoryLoad.Empty, parseHistory("room-golden", golden("room-history-legacy-list.json")))
    }

    @Test
    fun `production mode keeps encrypted histories independently for every room`() {
        val legacy = File(dir, "history.enc")
        val roomDirectory = File(dir, "chat-history")
        val cipher = FakeHistoryCipher()
        val store = newStore(legacy, cipher, roomDirectory = roomDirectory)

        assertTrue(store.save("room-a", listOf(message("a1"))))
        assertTrue(store.save("room-b", listOf(message("b1"))))

        val reopened = newStore(legacy, cipher, roomDirectory = roomDirectory)
        assertEquals(listOf("a1"), reopened.load("room-a").map { it.id })
        assertEquals(listOf("b1"), reopened.load("room-b").map { it.id })
        assertEquals("room ids are not exposed in filenames", 2, roomDirectory.listFiles()?.size)
        assertTrue(reopened.clear())
        assertTrue(reopened.load("room-a").isEmpty())
        assertTrue(reopened.load("room-b").isEmpty())
    }

    @Test
    fun `room history store preserves all messages and photos beyond legacy caps`() {
        val file = File(dir, "history.enc")
        val roomDirectory = File(dir, "chat-history")
        val store = newStore(file, roomDirectory = roomDirectory)
        val messages = (0 until 240).map { index ->
            message("m$index").copy(imageBase64 = "photo-$index")
        }

        assertTrue(store.save("room-a", messages))
        val loaded = store.load("room-a")

        assertEquals(240, loaded.size)
        assertEquals(messages, loaded)
        assertEquals(HistoryLoad.Empty, store.loadOutcome("room-b"))
    }

    @Test
    fun `legacy single room file migrates only to its matching room`() {
        val legacy = File(dir, "history.enc")
        val roomDirectory = File(dir, "chat-history")
        val cipher = FakeHistoryCipher()
        assertTrue(newStore(legacy, cipher).save("room-a", listOf(message("legacy-a"))))

        val migratedStore = newStore(legacy, cipher, roomDirectory = roomDirectory)
        assertEquals(listOf("legacy-a"), migratedStore.load("room-a").map { it.id })
        assertTrue("legacy copy is removed only after a successful migration", !legacy.exists())
        assertTrue(migratedStore.load("room-b").isEmpty())
        assertEquals(listOf("legacy-a"), newStore(legacy, cipher, roomDirectory = roomDirectory).load("room-a").map { it.id })
    }

    @Test
    fun `clear removes quarantined room files even when their primary is gone`() {
        val legacy = File(dir, "history.enc")
        val roomDirectory = File(dir, "chat-history")
        val roomHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest("room-a".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val roomFile = File(roomDirectory, "history-$roomHash.enc")
        val store = newStore(legacy, roomDirectory = roomDirectory)
        roomDirectory.mkdirs()
        roomFile.writeBytes(byteArrayOf(0x01))

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        val quarantine = File(roomDirectory, roomFile.name + ".bak")
        assertTrue(quarantine.exists())
        assertTrue(store.clear())
        assertTrue("quarantine removed", !quarantine.exists())
    }

    @Test
    fun `history roundtrip returns messages for its own room`() {
        val messages = listOf(message("a"), message("b"))

        val plain = encodeHistory("room-a", messages)

        assertEquals(HistoryLoad.Loaded(messages), parseHistory("room-a", plain))
    }

    @Test
    fun `unknown chat history schema remains untouched`() {
        val file = File(dir, "history.enc")
        val cipher = FakeHistoryCipher()
        val unsupported = golden("chat-history-future.json")
        file.writeBytes(cipher.encrypt(unsupported))
        val store = newStore(file, cipher)
        val originalBytes = file.readBytes()

        assertEquals(HistoryLoad.Unsupported(77), store.loadOutcome("room-a"))
        assertFalse("неизвестную схему нельзя перезаписать", store.save("room-a", emptyList()))
        assertArrayEquals(originalBytes, file.readBytes())
        assertFalse(File(dir, "history.enc.bak").exists())
    }

    @Test
    fun `history of another room is empty`() {
        val plain = encodeHistory("room-a", listOf(message("a")))

        assertEquals(HistoryLoad.Empty, parseHistory("room-b", plain))
    }

    @Test
    fun `legacy 2_3_1 history without room id is empty not error`() {
        // До 2.3.2 в файле лежал просто JSON-массив сообщений. Это не сбой
        // чтения: данных текущей комнаты там нет, запись запрещать нельзя.
        val legacy = """[{"id":"old","text":"2.3.1","sentAtMillis":1}]"""
            .toByteArray(Charsets.UTF_8)

        assertEquals(HistoryLoad.Empty, parseHistory("room-a", legacy))
    }

    @Test
    fun `garbage history is empty not error`() {
        assertEquals(
            HistoryLoad.Empty,
            parseHistory("room-a", "не json".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun `empty plaintext is empty not error`() {
        assertEquals(HistoryLoad.Empty, parseHistory("room-a", ByteArray(0)))
    }

    @Test
    fun `unreadable file is error`() {
        val result = readHistory(
            roomId = "room-a",
            readBytes = { error("диск недоступен") },
            decrypt = { it },
        )

        assertEquals(HistoryLoad.Error, result)
    }

    @Test
    fun `short file is empty without decryption`() {
        var decrypted = false

        val result = readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(12) },
            decrypt = {
                decrypted = true
                it
            },
        )

        assertEquals(HistoryLoad.Empty, result)
        assertFalse("короткий файл не должен расшифровываться", decrypted)

        // 27 байт — ещё короткий; 28 (IV + тег) — уже идёт в decrypt.
        var decrypted27 = false
        readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(27) { 7 } },
            decrypt = {
                decrypted27 = true
                it
            },
        )
        assertFalse("27 байт — всё ещё короткий файл", decrypted27)

        var decrypted28 = false
        val atBoundary = readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(28) { 7 } },
            decrypt = {
                decrypted28 = true
                it
            },
        )
        assertTrue("28 байт — порог расшифровки", decrypted28)
        assertEquals(HistoryLoad.Empty, atBoundary)
    }

    @Test
    fun `current file needs four header bytes beyond the legacy minimum`() {
        val iv = ByteArray(12) { it.toByte() }
        val tag = ByteArray(16) { (it + 12).toByte() }
        val current = EncryptedFileFormat.wrap(iv, tag)
        assertEquals(32, current.size)
        for (size in listOf(27, 28, 31)) {
            org.junit.Assert.assertThrows(CiphertextCorruptedException::class.java) {
                EncryptedFileFormat.parseCurrent(current.copyOf(size))
            }
        }
        val parsed = EncryptedFileFormat.parseCurrent(current)
        assertArrayEquals(iv, parsed.iv)
        assertArrayEquals(tag, parsed.ciphertext)
    }

    @Test
    fun `failed decryption is error`() {
        // readHistory — чистая функция без файловых последствий: судьбу
        // битого файла решает только EncryptedMessageStore (тесты ниже).
        val result = readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(32) { 7 } },
            decrypt = { error("ключ отозван") },
        )

        assertEquals(HistoryLoad.Error, result)
    }

    @Test
    fun `history without room id belongs to no room`() {
        val noRoom = """{"messages":[]}""".toByteArray(Charsets.UTF_8)

        assertEquals(HistoryLoad.Empty, parseHistory("room-a", noRoom))
    }

    @Test
    fun `failed decryption preserves an existing quarantine until explicit clear`() {
        val file = File(dir, "history.enc")
        val corrupt = ByteArray(32) { 9 }
        file.writeBytes(corrupt)
        val existingBackup = byteArrayOf(1)
        File(dir, "history.enc.bak").writeBytes(existingBackup)
        val cipher = FakeHistoryCipher().apply { failDecrypt = true }
        val store = newStore(file, cipher)

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))

        val backup = File(dir, "history.enc.bak")
        assertTrue("битый файл остаётся доступным", file.exists())
        assertArrayEquals("существующий карантин не перезаписывается", existingBackup, backup.readBytes())
        assertEquals("ключ исправен — не сбрасываем", 0, cipher.resetKeyCalls)
        assertEquals(HistoryLoad.Error, newStore(file, cipher).loadOutcome("room-a"))
        assertTrue(store.clear())

        // Ключ снова годится: запись продолжается новым файлом.
        cipher.failDecrypt = false
        store.save("room-a", listOf(message("new")))

        assertTrue("save создаёт новый файл", file.exists())
        assertEquals(
            HistoryLoad.Loaded(listOf(message("new"))),
            store.loadOutcome("room-a"),
        )
    }

    @Test
    fun `decrypt failure without quarantine is error and keeps the file`() {
        val file = File(dir, "history.enc")
        file.writeBytes(ByteArray(32) { 9 })
        val cipher = FakeHistoryCipher().apply { failDecrypt = true }
        val store = newStore(file, cipher, rename = { _, _ -> false })

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))

        assertTrue("непонятное состояние нельзя трогать", file.exists())
        assertFalse(File(dir, "history.enc.bak").exists())
        assertEquals("ключ не сбрасывается без карантина", 0, cipher.resetKeyCalls)
        assertTrue(DiagnosticsLog.asText().contains("не удалось прочитать"))
    }

    @Test
    fun `read failure is error and keeps the file`() {
        val file = File(dir, "history.enc")
        file.writeBytes(ByteArray(32) { 9 })
        val store = newStore(file, readBytes = { throw IOException("диск недоступен") })

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))

        assertTrue("файл может прочитаться позже", file.exists())
        assertFalse("ошибка чтения не отправляет файл в карантин", File(dir, "history.enc.bak").exists())
        assertTrue(DiagnosticsLog.asText().contains("не удалось прочитать"))
    }

    @Test
    fun `save rewrites through rename without falling back to direct write`() {
        val file = File(dir, "history.enc")
        file.writeBytes(byteArrayOf(1, 2, 3))
        var renameCalls = 0
        // ФС, на которой rename поверх существующего файла не проходит.
        val store = newStore(
            file,
            rename = { from, to ->
                renameCalls += 1
                if (to.exists()) false else from.renameTo(to)
            },
        )

        assertFalse(store.save("room-a", listOf(message("new"))))

        assertEquals(1, renameCalls)
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        assertTrue(File(dir, "history.enc.tmp").exists())
    }

    @Test
    fun `save leaves the old file when rename cannot succeed`() {
        // «Файл» — непустой каталог: и rename, и delete на него не пройдут.
        val target = File(dir, "history.enc")
        target.mkdirs()
        File(target, "keep").writeBytes(byteArrayOf(7))
        val store = newStore(target, rename = { _, _ -> false })

        store.save("room-a", listOf(message("new")))

        assertTrue("основной файл не трогаем", target.isDirectory)
        assertArrayEquals("старая история на месте", byteArrayOf(7), File(target, "keep").readBytes())
        // Новые данные не потеряны: tmp — их единственная копия, поэтому
        // атомарный писатель оставляет его до следующего запуска.
        assertTrue("tmp остаётся единственной копией", File(dir, "history.enc.tmp").exists())
    }

    @Test
    fun `failed migration leaves the legacy file readable on restart`() {
        val file = File(dir, "history.enc")
        val cipher = FakeHistoryCipher().apply { legacyFormat = true }
        val messages = listOf(message("keep"))
        val legacyBytes = cipher.encrypt(encodeHistory("room-a", messages))
        file.writeBytes(legacyBytes)

        val failed = newStore(file, cipher, rename = { _, _ -> false })
        assertEquals(HistoryLoad.Loaded(messages, migrationPending = true), failed.loadOutcome("room-a"))
        assertArrayEquals(legacyBytes, file.readBytes())
        assertEquals(HistoryLoad.Loaded(messages), newStore(file, cipher).loadOutcome("room-a"))
        cipher.legacyFormat = false
        assertEquals(HistoryLoad.Loaded(messages), newStore(file, cipher).loadOutcome("room-a"))
    }

    @Test
    fun `failed clear preserves the confirmed snapshot until retry`() {
        val file = File(dir, "history.enc")
        val messages = listOf(message("keep"))
        assertTrue(newStore(file).save("room-a", messages))
        val temp = File(dir, "history.enc.tmp")
        temp.writeBytes(file.readBytes())

        val blocked = EncryptedMessageStore(file, FakeHistoryCipher(), writer = AtomicFileWriter(delete = { false }))
        assertFalse(blocked.clear())
        assertEquals(HistoryLoad.Loaded(messages), newStore(file).loadOutcome("room-a"))

        assertTrue(newStore(file).clear())
        assertEquals(HistoryLoad.Empty, newStore(file).loadOutcome("room-a"))
        assertFalse(temp.exists())
    }

    @Test
    fun `legacy file is rewritten in the current format after a successful load`() {
        val file = File(dir, "history.enc")
        val cipher = FakeHistoryCipher()
        val messages = listOf(message("keep"))
        file.writeBytes(cipher.encrypt(encodeHistory("room-a", messages)))
        cipher.encryptCalls = 0
        cipher.legacyFormat = true
        val store = newStore(file, cipher)

        assertEquals(HistoryLoad.Loaded(messages), store.loadOutcome("room-a"))
        assertEquals("легаси-файл переписан сразу после чтения", 1, cipher.encryptCalls)

        // Повторное чтение уже нового формата не пишет файл.
        cipher.legacyFormat = false
        assertEquals(HistoryLoad.Loaded(messages), store.loadOutcome("room-a"))
        assertEquals(1, cipher.encryptCalls)
    }

    @Test
    fun `invalid key is kept until explicit reset`() {
        val file = File(dir, "history.enc")
        val cipher = FakeHistoryCipher().apply {
            transientDecryptFailure = UnrecoverableKeyException("ключ отозван")
        }
        file.writeBytes(ByteArray(32) { 9 })
        val store = newStore(file, cipher)

        assertEquals(HistoryLoad.Error, store.loadOutcome("room-a"))
        assertTrue(file.exists())
        assertEquals(0, cipher.resetKeyCalls)
        assertTrue(store.clear())
        assertEquals(1, cipher.resetKeyCalls)
    }

    @Test
    fun `legacy file is quarantined without deleting the key`() {
        // Незашифрованный JSON 2.3.1 длиннее минимального файла, поэтому
        // продовый путь видит несовпадение тега. Файл уходит в .bak, ключ
        // остаётся — старая копия остаётся расшифруемой при возврате формата.
        val file = File(dir, "history.enc")
        val legacy = """[{"id":"old","text":"2.3.1","sentAtMillis":1}]"""
            .toByteArray(Charsets.UTF_8)
        file.writeBytes(legacy)
        val cipher = FakeHistoryCipher()

        assertEquals(HistoryLoad.Error, newStore(file, cipher).loadOutcome("room-a"))

        assertArrayEquals(legacy, File(dir, "history.enc.bak").readBytes())
        assertEquals("ключ не удаляем", 0, cipher.resetKeyCalls)
    }

    @Test
    fun `transient decrypt failure keeps the file without quarantine`() {
        // Несовпадение тега — карантин, а временный сбой Keystore/OOM — нет:
        // валидная история не должна уезжать в .bak из-за транзиентной ошибки.
        val file = File(dir, "history.enc")
        val cipher = FakeHistoryCipher().apply {
            transientDecryptFailure = IllegalStateException("keystore временно недоступен")
        }
        file.writeBytes(cipher.encrypt(encodeHistory("room-a", listOf(message("keep")))))

        assertEquals(HistoryLoad.Error, newStore(file, cipher).loadOutcome("room-a"))

        assertTrue("файл на месте", file.exists())
        assertFalse(".bak не создаётся", File(dir, "history.enc.bak").exists())
        assertEquals("ключ не сбрасываем", 0, cipher.resetKeyCalls)
    }

    @Test
    fun `save keeps tmp when commit lost the old file`() {
        // rename поверх не проходит; delete проходит; повторный rename — нет.
        // tmp остаётся единственной копией новых данных и не удаляется.
        val file = File(dir, "history.enc")
        file.writeBytes(byteArrayOf(7))
        val store = newStore(
            file,
            rename = { from, to ->
                if (to.exists()) {
                    to.delete()
                    false
                } else {
                    false
                }
            },
        )

        store.save("room-a", listOf(message("new")))

        assertFalse("основной файл удалён", file.exists())
        assertTrue("tmp — единственная копия, не удаляем", File(dir, "history.enc.tmp").exists())
    }
}
