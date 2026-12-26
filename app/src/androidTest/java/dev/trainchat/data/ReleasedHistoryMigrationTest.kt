package dev.trainchat.data

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.chat.HistoryLoad
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Форматы зафиксированы по исходникам тегов v2.3.2 и v2.3.3. */
@RunWith(AndroidJUnit4::class)
class ReleasedHistoryMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun migrates232ChatAndRoomHistory() = checkMigration(roomsUseTc1 = false)

    @Test
    fun migrates233ChatAndRoomHistory() = checkMigration(roomsUseTc1 = true)

    private fun checkMigration(roomsUseTc1: Boolean) {
        val directory = createTempDirectory(context.cacheDir.toPath(), "released-history-").toFile()
        val isolatedContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(directory.name, mode)
        }
        try {
            checkChatMigration(directory)
            checkRoomMigration(isolatedContext, roomsUseTc1)
        } finally {
            RoomHistoryRepository.resetForTests(AndroidKeyStoreCipher)
            context.deleteSharedPreferences(directory.name)
            directory.deleteRecursively()
        }
    }

    private fun checkChatMigration(directory: File) {
        val history = File(directory, "history.enc")
        val roomDirectory = File(directory, "chat-history")
        val plain = """
            {"roomId":"room-a","messages":[{"id":"message-a","text":"old message","sentAtMillis":1000,
            "isMine":false,"status":"Delivered","senderId":"old-peer"}]}
        """.trimIndent()
        AndroidKeyStoreHistoryFileCipher.encrypt(byteArrayOf())
        val legacy = encryptLegacy("trainchat_history", plain)
        history.writeBytes(legacy)
        val failingRename: (File, File) -> Boolean = { _, _ -> false }

        val firstOpen = EncryptedMessageStore(
            file = history,
            rename = failingRename,
            roomDirectory = roomDirectory,
        )
        val fallback = firstOpen.openRoom("room-a", 20) as HistoryLoad.Loaded
        assertTrue("verified legacy history remains readable after staging failure", fallback.migrationPending)
        assertEquals(listOf("message-a"), fallback.messages.map { it.id })
        assertArrayEquals("failed staging must preserve 2.3.3 source", legacy, history.readBytes())
        assertTrue(roomDirectory.listFiles().orEmpty().none { it.name.contains(".staging-") })

        val reopened = EncryptedMessageStore(file = history, roomDirectory = roomDirectory)
        val migrated = reopened.openRoom("room-a", 20) as HistoryLoad.Loaded
        assertFalse(migrated.migrationPending)
        assertEquals(listOf("message-a"), migrated.messages.map { it.id })
        assertFalse("successful migration removes 2.3.3 source", history.exists())
        assertTrue(reopened.load("room-b").isEmpty())
        repeat(2) {
            val fresh = EncryptedMessageStore(file = history, roomDirectory = roomDirectory)
            assertEquals(listOf("message-a"), fresh.load("room-a").map { it.id })
        }
    }

    @Test
    fun migrates241PerRoomSnapshotWithRealCipher() {
        val directory = createTempDirectory(context.cacheDir.toPath(), "released-241-").toFile()
        try {
            val roomDirectory = File(directory, "chat-history").apply { mkdirs() }
            val room = "room-241"
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(room.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            val legacy = File(roomDirectory, "history-$digest.enc")
            val plain = """
                {"roomId":"$room","messages":[{"id":"message-241","text":"saved 2.4.1",
                "sentAtMillis":1000,"isMine":false,"status":"Delivered","senderId":"peer"}],
                "schemaVersion":1}
            """.trimIndent()
            legacy.writeBytes(AndroidKeyStoreHistoryFileCipher.encrypt(plain.toByteArray(Charsets.UTF_8)))

            val store = EncryptedMessageStore(
                file = File(directory, "history.enc"),
                roomDirectory = roomDirectory,
            )
            val loaded = store.openRoom(room, 20) as HistoryLoad.Loaded
            assertEquals(listOf("message-241"), loaded.messages.map { it.id })
            assertFalse("successful per-room migration removes legacy snapshot", legacy.exists())
            assertEquals(listOf("message-241"), store.load(room).map { it.id })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsTamperedAndTruncatedStreamsWithoutDeletingSource() {
        AndroidKeyStoreHistoryFileCipher.encrypt(byteArrayOf())
        val plain = """
            {"roomId":"room-a","messages":[{"id":"message-a","text":"old message","sentAtMillis":1000,
            "isMine":false,"status":"Delivered","senderId":"old-peer"}],"schemaVersion":1}
        """.trimIndent()
        val legacy = encryptLegacy("trainchat_history", plain)
        val current = AndroidKeyStoreHistoryFileCipher.encrypt(plain.toByteArray(Charsets.UTF_8))
        val cases = listOf(
            "tampered-legacy" to legacy.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() },
            "truncated-legacy" to legacy.copyOf(legacy.size - 5),
            "truncated-current" to current.copyOf(current.size - 5),
            "invalid-version" to current.copyOf().also { it[3] = 99 },
        )
        val root = createTempDirectory(context.cacheDir.toPath(), "released-stream-errors-").toFile()
        try {
            for ((name, bytes) in cases) {
                val caseDir = File(root, name).apply { mkdirs() }
                val history = File(caseDir, "history.enc")
                history.writeBytes(bytes)
                val roomDirectory = File(caseDir, "chat-history")
                val failingRename: (File, File) -> Boolean = { _, _ -> false }
                val store = EncryptedMessageStore(
                    file = history,
                    rename = failingRename,
                    roomDirectory = roomDirectory,
                )
                assertEquals(name, HistoryLoad.Error, store.openRoom("room-a", 20))
                assertArrayEquals("$name must keep source bytes", bytes, history.readBytes())
                assertTrue(
                    "$name must leave no staging directory",
                    roomDirectory.listFiles().orEmpty().none { it.name.contains(".staging-") },
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun checkRoomMigration(isolatedContext: Context, useTc1: Boolean) {
        val history = File(isolatedContext.filesDir, "room_history.enc")
        val plain = """
            {"entries":[{"id":"entry-a","peerName":null,"displayName":"Old room","hostAddress":null,
            "port":8988,"pskBase64":"cHNr","wifiSsid":null,"wifiPassword":null,"lastConnectedAt":1000,"wasHost":false}],
            "lastSession":{"role":"Guest","payload":"old-payload","savedAt":1000}}
        """.trimIndent()
        AndroidKeyStoreCipher.encrypt(byteArrayOf())
        val legacy = encryptLegacy("trainchat_room_history", plain, useTc1)
        history.writeBytes(legacy)
        val repository = RoomHistoryRepository
        repository.resetForTests(AndroidKeyStoreCipher, AtomicFileWriter(rename = { _, _ -> false }))

        repository.init(isolatedContext)
        assertEquals(RoomHistoryIssue.Save, repository.issue.value)
        assertEquals(listOf("entry-a"), repository.entries.value.map { it.id })
        assertArrayEquals(legacy, history.readBytes())
        repeat(2) {
            repository.resetForTests(AndroidKeyStoreCipher)
            repository.init(isolatedContext)
            assertEquals(listOf("entry-a"), repository.entries.value.map { it.id })
            assertEquals("old-payload", repository.lastSession.value?.payload)
            assertTrue(EncryptedFileFormat.isCurrent(history.readBytes()))
        }
    }

    private fun encryptLegacy(alias: String, plain: String, useTc1: Boolean = false): ByteArray {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, store.getKey(alias, null) as SecretKey)
        val magic = if (useTc1) {
            cipher.updateAAD("trainchat/room-history/v1".toByteArray())
            "TC1".toByteArray()
        } else {
            byteArrayOf()
        }
        return magic + cipher.iv + cipher.doFinal(plain.toByteArray())
    }
}
