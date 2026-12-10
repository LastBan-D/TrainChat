package dev.trainchat.data

import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Скоупинг истории по комнате проверяется здесь, на байтах файла:
 * тесты [dev.trainchat.chat.ChatRepositoryTest] используют фейковое
 * хранилище и не заметят, если [EncryptedMessageStore] перестанет
 * проверять roomId.
 */
class MessageStoreTest {

    private fun message(id: String) = ChatMessage(
        id = id,
        text = "текст $id",
        sentAtMillis = 1_000L,
        isMine = false,
        status = MessageStatus.Delivered,
        senderId = "peer",
    )

    @Test
    fun `history roundtrip returns messages for its own room`() {
        val messages = listOf(message("a"), message("b"))

        val plain = encodeHistory("room-a", messages)

        assertEquals(messages, decodeHistory("room-a", plain))
    }

    @Test
    fun `history of another room is empty`() {
        val plain = encodeHistory("room-a", listOf(message("a")))

        assertTrue(decodeHistory("room-b", plain).isEmpty())
    }

    @Test
    fun `legacy 2_3_1 history without room id is ignored`() {
        // До 2.3.2 в файле лежал просто JSON-массив сообщений.
        val legacy = """[{"id":"old","text":"2.3.1","sentAtMillis":1}]"""
            .toByteArray(Charsets.UTF_8)

        assertTrue(decodeHistory("room-a", legacy).isEmpty())
    }
}
