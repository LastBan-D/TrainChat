package dev.trainchat.transport

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/**
 * Кадр протокола: `[2 байта длины BE][payload]`.
 *
 * Длина ограничена 65535 байтами, практический максимум — 64 КБ минус 1.
 * Один кадр = одно сообщение протокола (Protobuf) либо кусок файла.
 */
object FrameCodec {

    const val MAX_PAYLOAD_SIZE: Int = 0xFFFF

    fun encode(payload: ByteArray): ByteArray {
        require(payload.size <= MAX_PAYLOAD_SIZE) {
            "frame too large: ${payload.size} > $MAX_PAYLOAD_SIZE"
        }
        val framed = ByteArray(payload.size + 2)
        framed[0] = ((payload.size ushr 8) and 0xFF).toByte()
        framed[1] = (payload.size and 0xFF).toByte()
        payload.copyInto(destination = framed, destinationOffset = 2)
        return framed
    }

    fun decode(framed: ByteArray): ByteArray {
        require(framed.size >= 2) { "frame is too short: ${framed.size}" }
        val declared = ((framed[0].toInt() and 0xFF) shl 8) or (framed[1].toInt() and 0xFF)
        require(declared == framed.size - 2) {
            "length mismatch: declared=$declared, actual=${framed.size - 2}"
        }
        return framed.copyOfRange(2, framed.size)
    }
}

/**
 * Читает кадры из потока, корректно обрабатывая частичные чтения:
 * `InputStream.read` может вернуть меньше запрошенного.
 */
class FrameReader(private val input: InputStream) {

    /** @return payload кадра либо `null`, если поток штатно закрыт на границе кадра. */
    fun readFrame(onHeader: ((Int) -> Unit)? = null): ByteArray? {
        val first = input.read()
        if (first < 0) return null

        val second = input.read()
        if (second < 0) throw EOFException("stream ended inside frame header")

        val length = (first shl 8) or second
        onHeader?.invoke(length)
        val payload = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(payload, offset, length - offset)
            if (read < 0) throw EOFException("stream ended inside frame payload")
            offset += read
        }
        return payload
    }
}

/** Пишет кадры в поток. Потокобезопасен. */
class FrameWriter(private val output: OutputStream) {

    @Synchronized
    fun writeFrame(payload: ByteArray) {
        output.write(FrameCodec.encode(payload))
        output.flush()
    }
}
