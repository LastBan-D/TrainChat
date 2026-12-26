package dev.trainchat.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MultiRoomHistoryTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val store by lazy { EncryptedMessageStore(context) }

    @Before
    fun clearBefore() {
        assertTrue(store.clear())
    }

    @After
    fun clearAfter() {
        assertTrue(store.clear())
    }

    @Test
    fun `production store isolates and clears every room`() {
        assertTrue(store.save("room-a", listOf(message("a1"))))
        assertTrue(store.save("room-b", listOf(message("b1"))))

        assertEquals(listOf("a1"), store.load("room-a").map { it.id })
        assertEquals(listOf("b1"), store.load("room-b").map { it.id })
        assertTrue(store.clear())
        assertTrue(store.load("room-a").isEmpty())
        assertTrue(store.load("room-b").isEmpty())
    }

    @Test
    fun `production room history retains every message and photo until clear`() {
        val messages = (0 until 240).map { index ->
            message("m$index").copy(imageBase64 = "photo-$index")
        }

        assertTrue(store.save("room-unbounded", messages))
        assertEquals(messages, store.load("room-unbounded"))

        assertTrue(store.clear())
        assertTrue(store.load("room-unbounded").isEmpty())
    }

    @Test
    fun `legacy room history migrates without assigning it to another room`() {
        val legacyFile = File(context.filesDir, "history.enc")
        val legacyStore = EncryptedMessageStore(legacyFile)
        assertTrue(legacyStore.save("legacy-room", listOf(message("legacy-message"))))

        assertEquals(listOf("legacy-message"), store.load("legacy-room").map { it.id })
        assertTrue(store.load("different-room").isEmpty())
        assertEquals(listOf("legacy-message"), store.load("legacy-room").map { it.id })
    }

    @Test
    fun `pending accepted messages survive an unreadable history across store instances`() {
        val room = "recovery-room"
        val base = listOf(message("base"))
        assertTrue(store.save(room, base))
        val root = File(context.filesDir, "chat-history")
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(room.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val roomDir = File(root, "room-$digest")
        val manifest = File(roomDir, "manifest.enc")
        val goodManifest = manifest.readBytes()
        manifest.writeBytes(byteArrayOf(1, 2, 3, 4))

        val failed = EncryptedMessageStore(context)
        assertEquals(dev.trainchat.chat.HistoryLoad.Error, failed.openRoom(room, 50))
        assertTrue(
            "original bytes must be preserved as quarantine backup",
            File(roomDir, "manifest.enc.bak").exists(),
        )
        val accepted = message("accepted-while-unreadable")
        assertTrue(failed.savePending(room, listOf(accepted)))

        val restarted = EncryptedMessageStore(context)
        assertEquals(dev.trainchat.chat.HistoryLoad.Error, restarted.openRoom(room, 50))
        assertEquals(listOf("accepted-while-unreadable"), restarted.loadPending(room)?.map { it.id })
        assertTrue(File(roomDir, "manifest.enc.bak").exists())

        assertTrue(File(roomDir, "manifest.enc.bak").delete())
        manifest.writeBytes(goodManifest)
        val recovered = EncryptedMessageStore(context)
        val page = recovered.openRoom(room, 50) as dev.trainchat.chat.HistoryLoad.Loaded
        assertEquals(listOf("base"), page.messages.map { it.id })
        val pending = recovered.loadPending(room).orEmpty()
        assertEquals(listOf("accepted-while-unreadable"), pending.map { it.id })
        assertTrue(recovered.upsertMessages(room, pending))
        assertTrue(recovered.clearPending(room))

        val finalStore = EncryptedMessageStore(context)
        val after = finalStore.load(room)
        assertEquals(listOf("base", "accepted-while-unreadable"), after.map { it.id })
        assertTrue(finalStore.clear())
    }

    private fun message(id: String) = ChatMessage(
        id = id,
        text = "history $id",
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )
}
