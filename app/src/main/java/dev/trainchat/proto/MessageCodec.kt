package dev.trainchat.proto

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor

/**
 * Кодирование сообщений протокола в байты и обратно.
 *
 * CBOR выбран вместо JSON: бинарные данные (куски файлов) не раздуваются
 * base64, а служебные сообщения занимают десятки байт.
 */
@OptIn(ExperimentalSerializationApi::class)
object MessageCodec {

    private val cbor = Cbor {
        ignoreUnknownKeys = true
    }

    fun encode(message: Message): ByteArray =
        cbor.encodeToByteArray(Message.serializer(), message)

    /**
     * @throws kotlinx.serialization.SerializationException если кадр повреждён
     * или пришёл от несовместимой версии протокола.
     */
    fun decode(bytes: ByteArray): Message =
        cbor.decodeFromByteArray(Message.serializer(), bytes)
}
