package dev.trainchat.data

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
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
        val plain = """
            {"roomId":"room-a","messages":[{"id":"message-a","text":"old message","sentAtMillis":1000,
            "isMine":false,"status":"Delivered","senderId":"old-peer"}]}
        """.trimIndent()
        AndroidKeyStoreHistoryFileCipher.encrypt(byteArrayOf())
        val legacy = encryptLegacy("trainchat_history", plain)
        history.writeBytes(legacy)
        val failingWriter = AtomicFileWriter(rename = { _, _ -> false })

        val firstOpen = EncryptedMessageStore(file = history, writer = failingWriter)
        assertEquals(listOf("message-a"), firstOpen.load("room-a").map { it.id })
        assertArrayEquals(legacy, history.readBytes())
        repeat(2) {
            val reopened = EncryptedMessageStore(file = history)
            assertEquals(listOf("message-a"), reopened.load("room-a").map { it.id })
            assertTrue(reopened.load("room-b").isEmpty())
            assertTrue(EncryptedFileFormat.isCurrent(history.readBytes()))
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
