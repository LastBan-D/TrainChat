package dev.trainchat.data

import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.MessageStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

        assertEquals(HistoryLoad.Loaded(messages), parseHistory("room-a", plain))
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
            decrypt = { decrypted = true; it },
        )

        assertEquals(HistoryLoad.Empty, result)
        assertFalse("короткий файл не должен расшифровываться", decrypted)
    }

    @Test
    fun `failed decryption is error`() {
        val result = readHistory(
            roomId = "room-a",
            readBytes = { ByteArray(13) },
            decrypt = { error("ключ отозван") },
        )

        assertEquals(HistoryLoad.Error, result)
    }

    @Test
    fun `history without room id belongs to no room`() {
        val noRoom = """{"messages":[]}""".toByteArray(Charsets.UTF_8)

        assertEquals(HistoryLoad.Empty, parseHistory("room-a", noRoom))
    }
}
