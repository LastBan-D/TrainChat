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

    private fun message(id: String) = ChatMessage(
        id = id,
        text = "history $id",
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )
}
