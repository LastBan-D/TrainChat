package dev.trainchat.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import java.io.File
import java.io.IOException
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A3: последняя сессия живёт в зашифрованном файле вместе с историей комнат.
 * Android Keystore в Robolectric недоступен, поэтому шифр подменяется фейком.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomHistoryRepositoryTest {

    private lateinit var context: Context
    private lateinit var cipher: FakeCipher
    private val json = Json { ignoreUnknownKeys = true }

    private class FakeCipher : RoomHistoryCipher {
        private var key: Byte = 0x5A
        var failWrites = false
        var resetKeyCalls = 0
        var encryptCalls = 0
        var legacyFormat = false

        override fun encrypt(plain: ByteArray): ByteArray {
            if (failWrites) throw java.io.IOException("нет места")
            encryptCalls += 1
            return ByteArray(28) { key } + plain.map { (it.toInt() xor 0x5A).toByte() }
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = legacyFormat

        override fun decrypt(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty() || bytes[0] != key) {
                throw AEADBadTagException("файл зашифрован другим ключом")
            }
            return bytes.copyOfRange(28, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        /** Тест: ключ сменился (отозван), файл больше не читается. */
        fun rotateKey() {
            key = 0x33
        }

        override fun resetKey() {
            resetKeyCalls++
            key = 0x77
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cipher = FakeCipher()
        RoomHistoryRepository.resetForTests(cipher)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
            .edit().clear().commit()
        File(context.filesDir, "room_history.enc").delete()
        File(context.filesDir, "room_history.enc.bak").delete()
        // Неудачный rename оставляет tmp как единственную копию данных:
        // без очистки он протёк бы в следующий тест.
        File(context.filesDir, "room_history.enc.tmp").delete()
        File(context.filesDir, "room_history.enc.tmp.write").delete()
        RoomHistoryRepository.resetForTests(FakeCipher())
    }

    private fun payload(pskByte: Int = 7, wifi: Boolean = false) = PairingPayload(
        port = 8988,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { pskByte.toByte() }),
        displayName = "Комната",
        wifiSsid = if (wifi) "TrainChat" else null,
        wifiPassword = if (wifi) "password123" else null,
    )

    private fun entry(pskByte: Int = 7) = RoomHistoryEntry(
        id = "entry-$pskByte",
        peerName = "Телефон",
        displayName = "Комната",
        hostAddress = "192.168.1.5",
        port = 8988,
        pskBase64 = payload(pskByte).pskBase64,
        wifiSsid = null,
        wifiPassword = null,
        lastConnectedAt = 1_000L,
        wasHost = false,
    )

    private val historyFile get() = File(context.filesDir, "room_history.enc")
    private val tmpFile get() = File(context.filesDir, "room_history.enc.tmp")

    private fun golden(name: String): String = requireNotNull(javaClass.classLoader?.getResourceAsStream("golden/$name"))
        .use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun `golden room history snapshots support legacy current and future schema detection`() {
        val legacy = decodeRoomHistorySnapshot(golden("room-history-legacy-list.json"))
        val current = decodeRoomHistorySnapshot(golden("room-history-current.json"))
        val future = decodeRoomHistorySnapshot(golden("room-history-future.json"))

        assertEquals(1, legacy.schemaVersion)
        assertEquals("entry-legacy", legacy.entries.single().id)
        assertEquals(CURRENT_ROOM_HISTORY_SCHEMA, current.schemaVersion)
        assertEquals("entry-current", current.entries.single().id)
        assertEquals(77, future.schemaVersion)
    }

    /** Расшифрованный основной файл: «что реально лежит на диске». */
    private fun readHistoryFile(): RoomHistoryFile = json.decodeFromString(
        cipher.decrypt(historyFile.readBytes()).toString(Charsets.UTF_8),
    )

    @Test
    fun `legacy shared prefs session is migrated and removed`() {
        val prefs = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
        val saved = payload()
        prefs.edit()
            .putString("session_role", "host")
            .putString("session_payload", saved.encode())
            .putLong("session_at", System.currentTimeMillis())
            .commit()

        RoomHistoryRepository.init(context)

        val restored = RoomHistoryRepository.lastSession.value
        assertNotNull(restored)
        assertEquals("host", restored?.role)
        assertEquals(saved.encode(), restored?.payload)
        assertNull(
            "payload не должен остаться в открытых prefs",
            prefs.getString("session_payload", null),
        )
        assertNull(prefs.getString("session_role", null))
        assertNull(prefs.getString("session_at", null))
        val onDisk = File(context.filesDir, "room_history.enc").readBytes()
        assertFalse(
            "PSK не должен лежать открытым текстом",
            onDisk.toString(Charsets.UTF_8).contains(saved.pskBase64),
        )
    }

    @Test
    fun `legacy list file is read and rewritten in new format`() {
        val legacy = listOf(entry(pskByte = 1))
        val plain = json.encodeToString(legacy).toByteArray(Charsets.UTF_8)
        File(context.filesDir, "room_history.enc").writeBytes(cipher.encrypt(plain))

        RoomHistoryRepository.init(context)

        assertEquals(legacy, RoomHistoryRepository.entries.value)
        val rewritten = json.decodeFromString<RoomHistoryFile>(
            cipher.decrypt(File(context.filesDir, "room_history.enc").readBytes())
                .toString(Charsets.UTF_8),
        )
        assertEquals(legacy, rewritten.entries)
        assertNull(rewritten.lastSession)
    }

    @Test
    fun `unknown room history schema remains untouched`() {
        val plain = golden("room-history-future.json").toByteArray(Charsets.UTF_8)
        historyFile.writeBytes(cipher.encrypt(plain))
        val originalBytes = historyFile.readBytes()

        RoomHistoryRepository.init(context)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()

        assertEquals(RoomHistoryIssue.Read, RoomHistoryRepository.issue.value)
        assertArrayEquals(originalBytes, historyFile.readBytes())
        assertFalse(File(context.filesDir, "room_history.enc.bak").exists())
    }

    @Test
    fun `last session survives restart with its role`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()

        // Перезапуск процесса: кэш сброшен, файл остался.
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)

        val restored = RoomHistoryRepository.lastSession.value
        assertEquals("guest", restored?.role)
        assertEquals(payload().encode(), restored?.payload)
    }

    @Test
    fun `hotspot session is not offered for return`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.saveSessionAsync("host", payload(wifi = true))
        RoomHistoryRepository.awaitWritesForTests()

        assertNull(
            "точка доступа после перезапуска недоступна",
            RoomHistoryRepository.lastSession.value,
        )
    }

    @Test
    fun `room history keeps host signing key for v5 reconnect`() {
        val hostKey = dev.trainchat.crypto.SoftwareDeviceIdentity.publicKeyBase64()
        val saved = payload().copy(hostSigningKey = hostKey)
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(saved, "Хост", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()

        val entry = RoomHistoryRepository.entries.value.single()
        assertEquals(hostKey, entry.hostSigningKey)
        assertEquals(hostKey, entry.toPayload().hostSigningKey)

        // Перезапуск процесса: ключ должен читаться с диска и попадать в payload.
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertEquals(hostKey, RoomHistoryRepository.entries.value.single().hostSigningKey)
        assertEquals(hostKey, RoomHistoryRepository.entries.value.single().toPayload().hostSigningKey)
    }

    @Test
    fun `remember without key preserves previously stored host signing key`() {
        val hostKey = dev.trainchat.crypto.SoftwareDeviceIdentity.publicKeyBase64()
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload().copy(hostSigningKey = hostKey), "Хост", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        // Старая запись истории/сессия без ключа не должна затирать уже известный ключ.
        RoomHistoryRepository.rememberAsync(payload(), "Хост", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()

        assertEquals(1, RoomHistoryRepository.entries.value.size)
        assertEquals(hostKey, RoomHistoryRepository.entries.value.single().hostSigningKey)
    }

    @Test
    fun `closing session keeps room history`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()

        RoomHistoryRepository.clearLastSessionAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertNull(RoomHistoryRepository.lastSession.value)
        assertEquals(1, RoomHistoryRepository.entries.value.size)

        // «Очистить историю комнат» стирает и маршрут восстановления.
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()
        RoomHistoryRepository.clearAsync()
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(0, RoomHistoryRepository.entries.value.size)
        assertNull(RoomHistoryRepository.lastSession.value)
    }

    @Test
    fun `closing session rewrites null even when memory was already null`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()

        // На диске сессия есть, в памяти уже null. Прежний early return
        // оставлял её на диске, и «Вернуться» предлагалась после перезапуска.
        RoomHistoryRepository.clearLastSessionInMemoryForTests()

        RoomHistoryRepository.clearLastSessionAsync()
        RoomHistoryRepository.awaitWritesForTests()

        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertNull(RoomHistoryRepository.lastSession.value)
    }

    @Test
    fun `rooms with the same address but different psk are not merged`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(pskByte = 1), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        RoomHistoryRepository.rememberAsync(payload(pskByte = 2), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()

        assertEquals(2, RoomHistoryRepository.entries.value.size)

        // Повторный вход в ту же комнату обновляет запись, а не добавляет новую.
        RoomHistoryRepository.rememberAsync(payload(pskByte = 1), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(2, RoomHistoryRepository.entries.value.size)
    }

    @Test
    fun `restoring legacy address as BLE updates the same room and preserves its key`() {
        RoomHistoryRepository.init(context)
        val key = dev.trainchat.crypto.SoftwareDeviceIdentity.publicKeyBase64()
        val legacy = payload(wifi = true).copy(port = 9123, hostAddress = "192.168.43.1", hostSigningKey = key)
        RoomHistoryRepository.rememberAsync(legacy, "Host", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        val id = RoomHistoryRepository.entries.value.single().id

        RoomHistoryRepository.rememberAsync(payload(), "Host renamed", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        val restored = RoomHistoryRepository.entries.value.single()
        assertEquals(id, restored.id)
        assertEquals(key, restored.hostSigningKey)
        assertEquals("Host renamed", restored.peerName)
        assertNull(restored.hostAddress)
        assertNull(restored.wifiSsid)

        RoomHistoryRepository.rememberAsync(payload(), null, wasHost = true)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(2, RoomHistoryRepository.entries.value.size)
    }

    @Test
    fun `room directory keeps every room until explicit clear`() {
        RoomHistoryRepository.init(context)

        repeat(24) { index ->
            RoomHistoryRepository.rememberAsync(payload(pskByte = index + 1), "Телефон $index", wasHost = false)
        }
        RoomHistoryRepository.awaitWritesForTests()

        assertEquals(24, RoomHistoryRepository.entries.value.size)
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertEquals(24, RoomHistoryRepository.entries.value.size)

        RoomHistoryRepository.clearAsync()
        RoomHistoryRepository.awaitWritesForTests()
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())
    }

    @Test
    fun `legacy file is rewritten after a successful load`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        val before = cipher.encryptCalls

        // Следующий старт видит старый формат и обязан переписать файл.
        cipher.legacyFormat = true
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)

        assertEquals(1, RoomHistoryRepository.entries.value.size)
        assertTrue(
            "файл старого формата должен быть перезаписан",
            cipher.encryptCalls > before,
        )
    }

    @Test
    fun `unreadable file is quarantined without destroying the key`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(1, RoomHistoryRepository.entries.value.size)

        // Ключ сменился (отозван): старый файл больше не расшифровывается.
        cipher.rotateKey()
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)

        assertTrue(
            "битый файл должен уйти в карантин",
            File(context.filesDir, "room_history.enc.bak").exists(),
        )
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())
        assertNull(RoomHistoryRepository.lastSession.value)
        assertEquals(
            "несовпадение тега — это не повод удалять ключ: файл сохранён в .bak",
            0,
            cipher.resetKeyCalls,
        )
    }

    @Test
    fun `hotspot session in legacy prefs is dropped with the keys`() {
        val prefs = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
        val saved = payload(wifi = true)
        prefs.edit()
            .putString("session_role", "host")
            .putString("session_payload", saved.encode())
            .putLong("session_at", System.currentTimeMillis())
            .commit()

        RoomHistoryRepository.init(context)

        assertNull(
            "hotspot-сессия не должна предлагаться после перезапуска",
            RoomHistoryRepository.lastSession.value,
        )
        assertNull(prefs.getString("session_payload", null))
        assertNull(prefs.getString("session_role", null))
    }

    @Test
    fun `failed migration keeps legacy keys for the next launch`() {
        val prefs = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
        val saved = payload()
        prefs.edit()
            .putString("session_role", "host")
            .putString("session_payload", saved.encode())
            .putLong("session_at", System.currentTimeMillis())
            .commit()
        cipher.failWrites = true

        RoomHistoryRepository.init(context)

        // В памяти сессия доступна, но из prefs не удалена: запись не удалась.
        assertNotNull(RoomHistoryRepository.lastSession.value)
        assertEquals(saved.encode(), prefs.getString("session_payload", null))
        assertEquals("host", prefs.getString("session_role", null))
        assertTrue((prefs.getLong("session_at", 0L)) > 0L)
    }

    @Test
    fun `clear removes the legacy session left after failed migration`() {
        val prefs = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .putString("session_role", "host")
                .putString("session_payload", payload().encode())
                .putLong("session_at", 100L)
                .commit(),
        )
        cipher.failWrites = true
        RoomHistoryRepository.init(context)
        assertTrue(prefs.contains("session_payload"))

        cipher.failWrites = false
        RoomHistoryRepository.clearAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertFalse(prefs.contains("session_role"))
        assertFalse(prefs.contains("session_payload"))
        assertFalse(prefs.contains("session_at"))
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertNull(RoomHistoryRepository.lastSession.value)
    }

    @Test
    fun `hotspot session after guest clears saved session on disk`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()
        val file = File(context.filesDir, "room_history.enc")
        val before = json.decodeFromString<RoomHistoryFile>(
            cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8),
        )
        assertNotNull("гостевая сессия записана", before.lastSession)

        RoomHistoryRepository.saveSessionAsync("host", payload(wifi = true))
        RoomHistoryRepository.awaitWritesForTests()
        val after = json.decodeFromString<RoomHistoryFile>(
            cipher.decrypt(file.readBytes()).toString(Charsets.UTF_8),
        )
        assertNull("hotspot-сессия стирает сохранённую на диске", after.lastSession)
        assertNull(RoomHistoryRepository.lastSession.value)

        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertNull("после перезапуска возврат не предлагается", RoomHistoryRepository.lastSession.value)
    }

    @Test
    fun `clear removes quarantined backup and temp file`() {
        val dir = context.filesDir
        val backup = File(dir, "room_history.enc.bak")
        val tmp = File(dir, "room_history.enc.tmp")
        backup.writeBytes(byteArrayOf(1, 2, 3))
        tmp.writeBytes(byteArrayOf(4, 5, 6))

        RoomHistoryRepository.init(context)
        RoomHistoryRepository.clearAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertFalse("карантин может содержать старый PSK", backup.exists())
        assertFalse("временный файл тоже может содержать PSK", tmp.exists())
    }

    @Test
    fun `incomplete legacy prefs are fully removed`() {
        val prefs = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("session_role", "host")
            .putLong("session_at", System.currentTimeMillis())
            .commit()

        RoomHistoryRepository.init(context)

        assertNull(prefs.getString("session_role", null))
        assertNull(prefs.getString("session_payload", null))
        assertEquals(0L, prefs.getLong("session_at", 0L))
    }

    @Test
    fun `atomic write succeeds and replaces the file`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(pskByte = 1), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        val oldBytes = historyFile.readBytes()

        val written = RoomHistoryRepository.writeForTests(listOf(entry(pskByte = 2)), null)

        assertTrue("успешная запись должна вернуть true", written)
        assertFalse("после успешного rename tmp не должен остаться", tmpFile.exists())
        assertFalse(
            "старый файл должен быть заменён",
            historyFile.readBytes().contentEquals(oldBytes),
        )
        assertEquals(
            "в файле — новые данные",
            listOf(entry(pskByte = 2)),
            readHistoryFile().entries,
        )
    }

    @Test
    fun `failed rename keeps the old file and the tmp copy`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(pskByte = 1), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        val oldBytes = historyFile.readBytes()

        // Rename всегда падает, удаление старого файла тоже: типичный сбой ФС.
        RoomHistoryRepository.resetForTests(
            cipher,
            AtomicFileWriter(rename = { _, _ -> false }, delete = { false }),
        )
        val written = RoomHistoryRepository.writeForTests(listOf(entry(pskByte = 2)), null)

        assertFalse("неудачный rename — не успех", written)
        assertTrue(
            "старый файл должен остаться нетронутым",
            historyFile.readBytes().contentEquals(oldBytes),
        )
        assertTrue(
            "tmp — единственная копия новых данных, его нельзя удалять",
            tmpFile.exists(),
        )
        assertEquals(
            "tmp содержит именно новые данные",
            listOf(entry(pskByte = 2)),
            json.decodeFromString<RoomHistoryFile>(
                cipher.decrypt(tmpFile.readBytes()).toString(Charsets.UTF_8),
            ).entries,
        )
    }

    @Test
    fun `failed tmp write deletes the partial tmp and keeps the old file`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(pskByte = 1), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        val oldBytes = historyFile.readBytes()

        RoomHistoryRepository.resetForTests(
            cipher,
            AtomicFileWriter(
                // Запись оборвалась на середине: на диске неполный tmp.
                write = { target, _ ->
                    target.writeBytes(byteArrayOf(1, 2, 3))
                    throw IOException("нет места")
                },
            ),
        )
        val written = RoomHistoryRepository.writeForTests(listOf(entry(pskByte = 2)), null)

        assertFalse("сбой записи — не успех", written)
        assertFalse("неполный tmp не должен остаться на диске", tmpFile.exists())
        assertTrue(
            "старый файл должен остаться нетронутым",
            historyFile.readBytes().contentEquals(oldBytes),
        )
    }

    @Test
    fun `no direct write to the main file`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(pskByte = 1), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        val oldBytes = historyFile.readBytes()
        val oldHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(oldBytes)

        // Rename падает исключением: раньше за этим шёл file.writeBytes.
        RoomHistoryRepository.resetForTests(
            cipher,
            AtomicFileWriter(rename = { _, _ -> throw IOException("rename недоступен") }),
        )
        val written = RoomHistoryRepository.writeForTests(listOf(entry(pskByte = 2)), null)

        assertFalse("при сбое rename записи нет", written)
        val nowHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(historyFile.readBytes())
        assertArrayEquals(
            "основной файл не должен меняться: прямой записи быть не может",
            oldHash,
            nowHash,
        )
    }

    @Test
    fun `failed replacement leaves both versions readable`() {
        historyFile.writeBytes(byteArrayOf(9, 9, 9))
        val writer = AtomicFileWriter(rename = { _, _ -> false })

        assertFalse(writer.writeAtomic(historyFile, byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(9, 9, 9), historyFile.readBytes())
        assertArrayEquals(byteArrayOf(1, 2, 3), tmpFile.readBytes())
    }

    @Test
    fun `temporary copy is recovered when main file is missing`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(pskByte = 2), "Телефон", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        assertTrue(historyFile.renameTo(tmpFile))

        repeat(2) {
            RoomHistoryRepository.resetForTests(cipher)
            RoomHistoryRepository.init(context)
            assertEquals(payload(pskByte = 2).pskBase64, RoomHistoryRepository.entries.value.single().pskBase64)
            assertTrue(historyFile.isFile)
            assertFalse(tmpFile.exists())
        }
    }

    @Test
    fun `failed room and session updates retain the confirmed snapshot and can be retried`() = runBlocking {
        val repository = RoomHistoryRepository
        val initial = payload(pskByte = 1)
        val next = payload(pskByte = 2)
        var failRename = false
        var renameCalls = 0
        val writer = AtomicFileWriter(rename = { source, target ->
            renameCalls += 1
            (!failRename || target == tmpFile) && AtomicFileWriter.atomicReplace(source, target)
        })
        repository.resetForTests(cipher, writer)
        repository.init(context)
        repository.rememberAsync(initial, "first", wasHost = false)
        repository.awaitWritesForTests()
        repository.saveSessionAsync("Guest", initial)
        repository.awaitWritesForTests()
        val confirmed = readHistoryFile()
        failRename = true
        repository.rememberAsync(next, "next", wasHost = false)
        repository.awaitWritesForTests()
        assertEquals(RoomHistoryIssue.Save, repository.issue.value)
        assertEquals(confirmed, readHistoryFile())

        val before = renameCalls
        repository.saveSessionAsync("Host", next)
        repository.awaitWritesForTests()
        assertEquals(2, renameCalls - before)
        assertEquals(RoomHistoryIssue.Save, repository.issue.value)
        repository.clearLastSessionAsync()
        repository.awaitWritesForTests()
        assertEquals(RoomHistoryIssue.Save, repository.issue.value)
        assertEquals(confirmed, readHistoryFile())

        failRename = false
        repository.retryAsync()
        withTimeout(5_000) { repository.issue.first { it == null } }
        repository.resetForTests(cipher)
        repository.init(context)
        assertEquals(setOf(initial.pskBase64, next.pskBase64), repository.entries.value.map { it.pskBase64 }.toSet())
        assertNull(repository.lastSession.value)
    }

    @Test
    fun `partial clear is reported and retry keeps the last session cleared`() = runBlocking {
        val repository = RoomHistoryRepository
        val backup = File(context.filesDir, "room_history.enc.bak")
        var failBackupDelete = true
        val writer = AtomicFileWriter(delete = { candidate ->
            !(failBackupDelete && candidate == backup) && candidate.delete()
        })
        repository.resetForTests(cipher, writer)
        repository.init(context)
        repository.rememberAsync(payload(), "first", wasHost = false)
        repository.awaitWritesForTests()
        repository.saveSessionAsync("Guest", payload())
        repository.awaitWritesForTests()
        val session = repository.lastSession.value
        historyFile.copyTo(backup)
        val prefs = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
        assertTrue(
            prefs.edit()
                .putString("session_role", "guest")
                .putString("session_payload", payload().encode())
                .putLong("session_at", 100L)
                .commit(),
        )

        repository.clearAsync()
        repository.awaitWritesForTests()
        assertEquals(RoomHistoryIssue.Clear, repository.issue.value)
        assertTrue(backup.isFile)
        assertFalse("a partial clear must not leave the legacy session available for import", prefs.contains("session_payload"))
        assertEquals(RoomHistoryFile(emptyList(), null), readHistoryFile())

        failBackupDelete = false
        repository.retryAsync()
        withTimeout(5_000) { repository.issue.first { it == null } }
        assertFalse(backup.exists())
        repeat(2) {
            repository.resetForTests(cipher)
            repository.init(context)
            assertTrue(repository.entries.value.isEmpty())
            assertNull(repository.lastSession.value)
        }
    }
}
