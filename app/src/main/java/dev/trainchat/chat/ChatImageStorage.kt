package dev.trainchat.chat

import android.graphics.BitmapFactory
import android.util.Base64

private const val MAX_IN_MEMORY_IMAGE_CHARS = 32_000_000
internal const val MAX_CHAT_IMAGE_BYTES = 180_000
internal const val MAX_PENDING_IMAGE_CHARS = 2_000_000

/** Base64, encoded-size, format, and decoded-dimension checks before storing a peer photo. */
internal fun isSafeChatImage(base64: String): Boolean {
    if (base64.isBlank() || base64.length > ChatRepository.MAX_IMAGE_BASE64 || base64.length % 4 != 0) return false
    if (!base64.all(::isBase64Character)) return false
    val bytes = runCatching { Base64.decode(base64, Base64.NO_WRAP) }.getOrNull() ?: return false
    if (bytes.size > MAX_CHAT_IMAGE_BYTES) return false

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds) }
    val mime = bounds.outMimeType ?: detectImageMime(bytes)
    return isSafeChatImageBounds(mime, bounds.outWidth, bounds.outHeight)
}

private fun isBase64Character(character: Char): Boolean = when (character) {
    in 'A'..'Z', in 'a'..'z', in '0'..'9', '+', '/', '=' -> true
    else -> false
}

private fun detectImageMime(bytes: ByteArray): String? = when {
    bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> "image/jpeg"
    bytes.size >= 8 &&
        bytes.take(8).map { it.toInt() and 0xFF } ==
        listOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
    bytes.size >= 12 &&
        bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
        bytes.copyOfRange(8, 12).decodeToString() == "WEBP" -> "image/webp"
    else -> null
}

internal fun isSafeChatImageBounds(mime: String?, width: Int, height: Int): Boolean = mime in SAFE_IMAGE_MIME_TYPES &&
    width in 1..MAX_CHAT_IMAGE_SIDE &&
    height in 1..MAX_CHAT_IMAGE_SIDE &&
    width.toLong() * height in 1..MAX_CHAT_IMAGE_PIXELS

private const val MAX_CHAT_IMAGE_SIDE = 10_000
private const val MAX_CHAT_IMAGE_PIXELS = 40_000_000L
private val SAFE_IMAGE_MIME_TYPES = setOf("image/jpeg", "image/png", "image/webp")

/**
 * Фото в памяти ограничены не только количеством сообщений: base64 от
 * 1000 сообщений — это гигабайты. Старые картинки вытесняем, текст и
 * метаданные сообщений остаются.
 */
internal fun capImageMemory(messages: List<ChatMessage>): List<ChatMessage> {
    var total = messages.sumOf { it.imageBase64?.length ?: 0 }
    if (total <= MAX_IN_MEMORY_IMAGE_CHARS) return messages
    val result = messages.toMutableList()
    for (index in result.indices) {
        if (total <= MAX_IN_MEMORY_IMAGE_CHARS) break
        val image = result[index].imageBase64
        if (image != null) {
            total -= image.length
            result[index] = result[index].copy(imageBase64 = null)
        }
    }
    return result
}

/**
 * Нарезка строки на кадры по лимиту байт.
 *
 * Кадр ограничен байтами, а не символами: `Ф` в UTF-8 — 2 байта, и
 * посимвольная нарезка (или `chunked`) дала бы кадр больше лимита.
 * Идём по code point'ам и считаем байты без аллокаций на символ —
 * старая версия делала `toString().toByteArray()` на каждый символ
 * и на 2 МБ текста вызывала jank/ANR на главном потоке.
 */
internal fun splitByUtf8Bytes(value: String, maxBytes: Int): List<String> {
    if (value.isEmpty()) return emptyList()
    val parts = mutableListOf<String>()
    var start = 0
    var used = 0
    var index = 0
    while (index < value.length) {
        val codePoint = value.codePointAt(index)
        val charCount = Character.charCount(codePoint)
        val size = when {
            codePoint < 0x80 -> 1
            codePoint < 0x800 -> 2
            codePoint < 0x1_0000 -> 3
            else -> 4
        }
        if (used + size > maxBytes && index > start) {
            parts += value.substring(start, index)
            start = index
            used = 0
        }
        used += size
        index += charCount
    }
    if (start < value.length) parts += value.substring(start)
    return parts
}

/** В истории держим только последние фото, иначе файл растёт до десятков МБ. */
internal fun compactImages(messages: List<ChatMessage>): List<ChatMessage> {
    var kept = 0
    return messages.asReversed().map { message ->
        if (message.imageBase64 == null) {
            message
        } else {
            kept++
            if (kept <= ChatRepository.MAX_STORED_IMAGES) message else message.copy(imageBase64 = null)
        }
    }.asReversed()
}
