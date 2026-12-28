package dev.trainchat.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.crypto.PairingPayload
import java.io.File
import java.security.UnrecoverableKeyException
import java.util.Base64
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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for init recovery, retry reloads, migration choice and lost-key clear. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomHistoryRepositoryBranchCoverageTest {
    private lateinit var context: Context
    private lateinit var cipher: FakeCipher
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private class FakeCipher : RoomHistoryCipher {
        private var key: Byte = 0x5A
        var failDecryptWith: Throwable? = null
        var legacyFormat = false
        var encryptCalls = 0
        var resetKeyCalls = 0

        override fun encrypt(plain: ByteArray): ByteArray {
            encryptCalls += 1
            return ByteArray(28) { key } + plain.map { (it.toInt() xor 0x5A).toByte() }
        }

        override fun decrypt(bytes: ByteArray): ByteArray {
            failDecryptWith?.let { throw it }
            if (bytes.isEmpty() || bytes[0] != key) {
                throw AEADBadTagException("wrong key")
            }
            return bytes.copyOfRange(28, bytes.size)
                .map { (it.toInt() xor 0x5A).toByte() }
                .toByteArray()
        }

        override fun needsRewrite(bytes: ByteArray): Boolean = legacyFormat

        override fun resetKey() {
            resetKeyCalls += 1
            key = 0x77
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cipher = FakeCipher()
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        clearFiles()
        RoomHistoryRepository.resetForTests(cipher)
    }

    @After
    fun tearDown() {
        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        clearFiles()
        RoomHistoryRepository.resetForTests(FakeCipher())
    }

    private fun clearFiles() {
        listOf(".enc", ".enc.bak", ".enc.tmp", ".enc.tmp.write").forEach { suffix ->
            File(context.filesDir, "room_history$suffix").delete()
        }
    }

    private val historyFile get() = File(context.filesDir, "room_history.enc")
    private val prefs get() = context.getSharedPreferences("trainchat", Context.MODE_PRIVATE)

    private fun payload(pskByte: Int = 7, hostAddress: String? = null) = PairingPayload(
        port = 8988,
        pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32) { pskByte.toByte() }),
        displayName = "Комната",
        hostAddress = hostAddress,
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

    private fun writeEncrypted(text: String) {
        historyFile.parentFile?.mkdirs()
        historyFile.writeBytes(cipher.encrypt(text.toByteArray(Charsets.UTF_8)))
    }

    private fun writeFutureSchema() {
        writeEncrypted(json.encodeToString(RoomHistoryFile(entries = emptyList(), lastSession = null, schemaVersion = 77)))
    }

    private fun writeCurrentFile(entries: List<RoomHistoryEntry>, lastSession: LastSession?) {
        writeEncrypted(json.encodeToString(RoomHistoryFile(entries = entries, lastSession = lastSession)))
    }

    @Test
    fun `init is idempotent and retry before initialization does nothing`() {
        RoomHistoryRepository.retryAsync()
        RoomHistoryRepository.awaitWritesForTests()
        assertNull(RoomHistoryRepository.issue.value)
        assertFalse(historyFile.exists())

        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(), "Peer", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(1, RoomHistoryRepository.entries.value.size)

        cipher.failDecryptWith = AEADBadTagException("would fail reload")
        RoomHistoryRepository.init(context)

        assertNull("second init must not reload or report an issue", RoomHistoryRepository.issue.value)
        assertEquals(1, RoomHistoryRepository.entries.value.size)
    }

    @Test
    fun `decode snapshot rejects text that is neither envelope nor entry list`() {
        assertThrows(CiphertextCorruptedException::class.java) {
            decodeRoomHistorySnapshot("{broken")
        }
        assertThrows(CiphertextCorruptedException::class.java) {
            decodeRoomHistorySnapshot("\"not an object or list\"")
        }
        val decoded = decodeRoomHistorySnapshot(json.encodeToString(listOf(entry())))
        assertEquals(listOf(entry()), decoded.entries)
        assertNull(decoded.lastSession)
    }

    @Test
    fun `retry reloads after read failure and rewrites a legacy list only when needed`() {
        writeFutureSchema()
        RoomHistoryRepository.init(context)
        assertEquals(RoomHistoryIssue.Read, RoomHistoryRepository.issue.value)
        val failedBytes = historyFile.readBytes()
        assertFalse(RoomHistoryRepository.writeForTests(emptyList(), null))
        assertTrue("readFailed write must not replace the file", failedBytes.contentEquals(historyFile.readBytes()))

        RoomHistoryRepository.retryAsync()
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(RoomHistoryIssue.Read, RoomHistoryRepository.issue.value)
        assertTrue(failedBytes.contentEquals(historyFile.readBytes()))

        val session = LastSession(role = "guest", payload = payload().encode(), savedAt = 2_000L)
        writeCurrentFile(listOf(entry(pskByte = 1)), session)
        RoomHistoryRepository.retryAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertNull(RoomHistoryRepository.issue.value)
        assertEquals(listOf(entry(pskByte = 1)), RoomHistoryRepository.entries.value)
        assertEquals(session, RoomHistoryRepository.lastSession.value)
        assertEquals(
            "current schema with marker needs no rewrite",
            listOf(entry(pskByte = 1)),
            readEntriesFromDisk(),
        )

        RoomHistoryRepository.resetForTests(cipher)
        writeFutureSchema()
        RoomHistoryRepository.init(context)
        assertEquals(RoomHistoryIssue.Read, RoomHistoryRepository.issue.value)
        writeEncrypted(json.encodeToString(listOf(entry(pskByte = 2))))
        RoomHistoryRepository.retryAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertNull(RoomHistoryRepository.issue.value)
        assertEquals(listOf(entry(pskByte = 2)), RoomHistoryRepository.entries.value)
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertEquals(listOf(entry(pskByte = 2)), RoomHistoryRepository.entries.value)
    }

    private fun readEntriesFromDisk(): List<RoomHistoryEntry> = json.decodeFromString<RoomHistoryFile>(
        cipher.decrypt(historyFile.readBytes()).toString(Charsets.UTF_8),
    ).entries

    @Test
    fun `clear after lost key resets the cipher and removes data`() {
        RoomHistoryRepository.init(context)
        RoomHistoryRepository.rememberAsync(payload(), "Peer", wasHost = false)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(1, RoomHistoryRepository.entries.value.size)

        cipher.failDecryptWith = UnrecoverableKeyException("key invalidated")
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertEquals(RoomHistoryIssue.Read, RoomHistoryRepository.issue.value)
        assertTrue(historyFile.exists())

        RoomHistoryRepository.clearAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertEquals(1, cipher.resetKeyCalls)
        assertNull(RoomHistoryRepository.issue.value)
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())
        assertNull(RoomHistoryRepository.lastSession.value)

        cipher.failDecryptWith = null
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)
        assertNull(RoomHistoryRepository.issue.value)
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())
        assertNull(RoomHistoryRepository.lastSession.value)
    }

    @Test
    fun `remember ignores blank psk and requires an initialized readable store`() {
        val blank = payload(pskByte = 1).copy(pskBase64 = "  ")
        RoomHistoryRepository.rememberAsync(blank, "Peer", wasHost = false)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.clearLastSessionAsync()
        RoomHistoryRepository.clearAsync()
        RoomHistoryRepository.awaitWritesForTests()
        assertFalse(historyFile.exists())
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())

        writeFutureSchema()
        RoomHistoryRepository.init(context)
        val original = historyFile.readBytes()
        RoomHistoryRepository.rememberAsync(payload(), "Peer", wasHost = false)
        RoomHistoryRepository.saveSessionAsync("guest", payload())
        RoomHistoryRepository.clearLastSessionAsync()
        RoomHistoryRepository.awaitWritesForTests()

        assertTrue("readFailed mutations must be ignored", original.contentEquals(historyFile.readBytes()))
        assertTrue(RoomHistoryRepository.entries.value.isEmpty())
        assertNull(RoomHistoryRepository.lastSession.value)
    }

    @Test
    fun `remember updates display name for the same room and separates room identity`() {
        RoomHistoryRepository.init(context)
        val base = payload(pskByte = 1, hostAddress = "192.168.1.5")
        RoomHistoryRepository.rememberAsync(base, "Peer A", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(1, RoomHistoryRepository.entries.value.size)

        val variants = listOf(
            base.copy(port = 8989) to "Peer A",
            base.copy(hostAddress = "10.0.0.2") to "Peer A",
            base to "Peer B",
            base to "Peer A",
        )
        val expectedSizes = listOf(2, 3, 3, 4)
        for ((index, variant) in variants.withIndex()) {
            val (payload, peerName) = variant
            val wasHost = index == 3
            RoomHistoryRepository.rememberAsync(payload, peerName, wasHost)
            RoomHistoryRepository.awaitWritesForTests()
            assertEquals("variant $index must be distinct", expectedSizes[index], RoomHistoryRepository.entries.value.size)
        }
        RoomHistoryRepository.rememberAsync(base.copy(pskBase64 = payload(pskByte = 2).pskBase64), "Peer A", false)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals(5, RoomHistoryRepository.entries.value.size)

        RoomHistoryRepository.rememberAsync(base, "Peer A", wasHost = false)
        RoomHistoryRepository.awaitWritesForTests()
        assertEquals("identical identity updates the existing entry", 5, RoomHistoryRepository.entries.value.size)
        assertEquals(
            1,
            RoomHistoryRepository.entries.value.count {
                it.port == base.port &&
                    it.hostAddress == base.hostAddress &&
                    !it.wasHost &&
                    it.pskBase64 == base.pskBase64
            },
        )
        assertEquals(
            "Peer A",
            RoomHistoryRepository.entries.value.single {
                it.port == base.port &&
                    it.hostAddress == base.hostAddress &&
                    !it.wasHost &&
                    it.pskBase64 == base.pskBase64
            }.peerName,
        )
    }

    @Test
    fun `legacy prefs migration keeps the newer existing session and drops legacy keys`() {
        val existing = LastSession(role = "host", payload = payload(pskByte = 1).encode(), savedAt = 5_000L)
        writeCurrentFile(emptyList(), existing)
        prefs.edit()
            .putString("session_role", "guest")
            .putString("session_payload", payload(pskByte = 2).encode())
            .putLong("session_at", 1_000L)
            .commit()

        RoomHistoryRepository.init(context)

        assertEquals(existing, RoomHistoryRepository.lastSession.value)
        assertNull(prefs.getString("session_role", null))
        assertNull(prefs.getString("session_payload", null))
        assertEquals(0L, prefs.getLong("session_at", 0L))

        context.getSharedPreferences("trainchat", Context.MODE_PRIVATE).edit().clear().commit()
        historyFile.delete()
        val older = existing.copy(savedAt = 1_000L)
        writeCurrentFile(emptyList(), older)
        val newerPayload = payload(pskByte = 3)
        prefs.edit()
            .putString("session_role", "guest")
            .putString("session_payload", newerPayload.encode())
            .putLong("session_at", 5_000L)
            .commit()
        RoomHistoryRepository.resetForTests(cipher)
        RoomHistoryRepository.init(context)

        val chosen = RoomHistoryRepository.lastSession.value
        assertEquals("guest", chosen?.role)
        assertEquals(newerPayload.encode(), chosen?.payload)
        assertEquals(5_000L, chosen?.savedAt)
        assertNull(prefs.getString("session_payload", null))
    }

    @Test
    fun `malformed legacy payload is dropped without restoring a session`() {
        prefs.edit()
            .putString("session_role", "host")
            .putString("session_payload", "not-a-pairing-payload")
            .putLong("session_at", 1_000L)
            .commit()

        RoomHistoryRepository.init(context)

        assertNull(RoomHistoryRepository.lastSession.value)
        assertNull(prefs.getString("session_payload", null))
        assertNull(prefs.getString("session_role", null))
        assertEquals(0L, prefs.getLong("session_at", 0L))
    }
}
