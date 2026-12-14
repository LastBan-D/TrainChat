package dev.trainchat.chat

import dev.trainchat.proto.ChatImageChunk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class ImageChunkAssembler(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
) {
    private class PendingImage(
        val slots: Array<String?>,
        val senderId: String?,
        val senderKey: String?,
    ) {
        var timeout: Job? = null
    }

    private val pending = mutableMapOf<String, PendingImage>()
    val size: Int get() = pending.size

    /**
     * Начать сборку фото. Повторный заголовок с тем же id не может сменить
     * автора/ключ: чужой pending отклоняется, а не перезаписывается.
     */
    fun begin(id: String, count: Int, senderId: String?, senderKey: String?): Boolean {
        val existing = pending[id]
        if (existing != null &&
            (existing.senderId != senderId || existing.senderKey != senderKey)
        ) {
            return false
        }
        if (existing == null && pending.size >= ChatRepository.MAX_PENDING_IMAGES) return false
        val image = PendingImage(arrayOfNulls(count), senderId, senderKey)
        pending.put(id, image)?.timeout?.cancel()
        image.timeout = scope.launch {
            delay(IMAGE_TRANSFER_TIMEOUT_MS)
            pending.remove(id, image)
        }
        return true
    }

    fun remove(id: String) {
        pending.remove(id)?.timeout?.cancel()
    }

    fun clear() {
        pending.values.forEach { it.timeout?.cancel() }
        pending.clear()
    }

    @Suppress("ReturnCount")
    suspend fun add(chunk: ChatImageChunk): String? {
        val image = pending[chunk.messageId] ?: return null
        // Чанк должен прийти от того же автора и с тем же ключом, что и заголовок.
        if (chunk.senderId != image.senderId) return null
        if (chunk.senderKey != image.senderKey) return null
        if (chunk.senderId.isNullOrBlank() || chunk.senderKey.isNullOrBlank()) return null
        val slots = image.slots
        if (chunk.total != slots.size ||
            chunk.index !in slots.indices ||
            chunk.data.length > ChatRepository.IMAGE_CHUNK_BYTES + 16
        ) {
            return null
        }
        slots[chunk.index] = chunk.data
        if (slots.any { it == null }) return null

        val assembled = withContext(dispatcher) {
            slots.joinToString(separator = "") { it.orEmpty() }
        }
        // Очистка комнаты, удаление либо новый заголовок могли прийти во время склейки.
        if (pending[chunk.messageId] !== image) return null
        remove(chunk.messageId)
        return assembled.takeIf { it.length <= ChatRepository.MAX_IMAGE_BASE64 }
    }

    private companion object {
        const val IMAGE_TRANSFER_TIMEOUT_MS = 120_000L
    }
}
