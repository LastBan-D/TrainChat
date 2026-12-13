package dev.trainchat.proto

import dev.trainchat.transport.FrameCodec
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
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

    fun encode(message: Message): ByteArray = cbor.encodeToByteArray(Message.serializer(), message)

    /**
     * @throws kotlinx.serialization.SerializationException если кадр повреждён
     * или пришёл от несовместимой версии протокола.
     */
    fun decode(bytes: ByteArray): Message {
        if (bytes.size > FrameCodec.MAX_PAYLOAD_SIZE) throw SerializationException("CBOR frame too large")
        CborBounds(bytes).check()
        return cbor.decodeFromByteArray(Message.serializer(), bytes)
    }
}

/** Ограничивает глубину и размеры контейнеров до входа в рекурсивный декодер. */
private class CborBounds(private val bytes: ByteArray) {
    private var offset = 0

    fun check() {
        item(0)
        if (offset != bytes.size) invalid()
    }

    private fun item(depth: Int) {
        if (depth >= MAX_DEPTH) invalid()
        val header = readByte()
        val major = header ushr 5
        val extra = header and 31
        if (extra == 31) {
            indefinite(major, depth)
            return
        }
        val value = argument(extra)
        when (major) {
            2, 3 -> offset += bounded(value)
            4 -> repeat(bounded(value)) { item(depth + 1) }
            5 -> repeat(bounded(value, 2)) {
                item(depth + 1)
                item(depth + 1)
            }
            6 -> item(depth + 1)
        }
    }

    private fun indefinite(major: Int, depth: Int) {
        if (major !in 2..5) invalid()
        while (peek() != 255) {
            if (major == 2 || major == 3) {
                val header = readByte()
                if (header ushr 5 != major || (header and 31) == 31) invalid()
                val length = bounded(argument(header and 31))
                offset += length
            } else {
                item(depth + 1)
                if (major == 5) item(depth + 1)
            }
        }
        offset++
    }

    private fun argument(extra: Int): Long {
        if (extra < 24) return extra.toLong()
        if (extra > 27) invalid()
        var value = 0L
        repeat(1 shl (extra - 24)) { value = (value shl 8) or readByte().toLong() }
        return value
    }

    private fun bounded(value: Long, bytesPerItem: Int = 1): Int {
        if (value < 0 || value > (bytes.size - offset) / bytesPerItem) invalid()
        return value.toInt()
    }

    private fun peek(): Int = bytes.getOrNull(offset)?.toInt()?.and(255) ?: invalid()

    private fun readByte(): Int = peek().also { offset++ }

    private fun invalid(): Nothing = throw SerializationException("Invalid CBOR frame")

    private companion object {
        const val MAX_DEPTH = 32
    }
}
