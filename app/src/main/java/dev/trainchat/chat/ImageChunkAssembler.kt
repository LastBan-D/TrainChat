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
    private val imageValidator: (String) -> Boolean,
) {
    private class PendingImage(
        val slots: Array<String?>,
        val senderId: String?,
        val senderKey: String?,
    ) {
        var timeout: Job? = null
        var storedChars = 0

        fun matches(
            count: Int,
            expectedSenderId: String?,
            expectedSenderKey: String?,
        ): Boolean = senderId == expectedSenderId &&
            senderKey == expectedSenderKey &&
            slots.size == count
    }

    private val pending = mutableMapOf<String, PendingImage>()
    private var pendingChars = 0
    val size: Int get() = pending.size

    fun contains(id: String): Boolean = id in pending
    val pendingCharacterCount: Int get() = pendingChars

    /**
     * Начать сборку фото. Повторный заголовок с тем же id не может сменить
     * автора/ключ: чужой pending отклоняется, а не перезаписывается.
     */
    fun begin(
        id: String,
        count: Int,
        senderId: String?,
        senderKey: String?,
        allowRechunk: Boolean = false,
        onTimeout: suspend () -> Unit = {},
    ): Boolean {
        val existing = pending[id]
        if (existing != null) {
            if (existing.matches(count, senderId, senderKey)) return true
            // Only a retry of the matching durable incomplete record can change
            // the chunk layout (e.g. after installing a newer sender). Never
            // reuse slots from the old layout or allow a different author.
            if (!allowRechunk || existing.senderId != senderId || existing.senderKey != senderKey) return false
            remove(id)
        }
        if (pending.size >= ChatRepository.MAX_PENDING_IMAGES) return false
        val image = PendingImage(arrayOfNulls(count), senderId, senderKey)
        pending[id] = image
        image.timeout = scope.launch {
            delay(IMAGE_TRANSFER_TIMEOUT_MS)
            if (pending.remove(id, image)) {
                pendingChars -= image.storedChars
                onTimeout()
            }
        }
        return true
    }

    fun remove(id: String) {
        pending.remove(id)?.let { image ->
            image.timeout?.cancel()
            pendingChars -= image.storedChars
        }
    }

    fun clear() {
        pending.values.forEach { it.timeout?.cancel() }
        pending.clear()
        pendingChars = 0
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
        val existing = slots[chunk.index]
        if (existing != null) {
            // A duplicate may be harmless, but it may not replace an occupied
            // slot with a different value and alter the assembled image.
            if (existing != chunk.data) return null
        } else {
            if (chunk.data.length > MAX_PENDING_IMAGE_CHARS - pendingChars) return null
            slots[chunk.index] = chunk.data
            image.storedChars += chunk.data.length
            pendingChars += chunk.data.length
        }
        if (slots.any { it == null }) return null

        val assembled = withContext(dispatcher) {
            slots.joinToString(separator = "") { it.orEmpty() }
                .takeIf { it.length <= ChatRepository.MAX_IMAGE_BASE64 && imageValidator(it) }
        }
        // Очистка комнаты, удаление либо новый заголовок могли прийти во время склейки.
        if (pending[chunk.messageId] !== image) return null
        remove(chunk.messageId)
        return assembled
    }

    companion object {
        const val IMAGE_TRANSFER_TIMEOUT_MS = 120_000L
    }
}
