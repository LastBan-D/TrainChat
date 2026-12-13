package dev.trainchat.chat

private const val MAX_IN_MEMORY_IMAGE_CHARS = 32_000_000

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
