package dev.trainchat.data

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** Encrypted deletion metadata kept separately from message content and attachments. */
internal class DiscardedMessageStore(private val directory: File, private val cipher: HistoryFileCipher) {
    private val writer = AtomicFileWriter()
    private var cached: DiscardedMessages? = null

    @Suppress("TooGenericExceptionCaught")
    fun contains(roomId: String, id: String): Boolean? = try {
        id in read(roomId).ids
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    fun remember(roomId: String, ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return true
        val stored = read(roomId)
        if (stored.ids.containsAll(ids)) return true
        val updated = stored.copy(ids = stored.ids + ids)
        if (!directory.isDirectory && !directory.mkdirs()) return false
        val bytes = cipher.encryptArtifact(file(roomId).name, Json.encodeToString(updated).toByteArray(Charsets.UTF_8))
        return writer.writeAtomic(file(roomId), bytes).also { saved -> cached = updated.takeIf { saved } }
    }

    fun clearBeforeKeyReset(listFiles: (File) -> Array<File>?): Boolean {
        if (!directory.exists()) return true
        val files = listFiles(directory) ?: return false
        val cleared = files.mapNotNull { FILE_ARTIFACT.matchEntire(it.name)?.groupValues?.get(1) }
            .distinct()
            .all { writer.clear(File(directory, it)) }
        if (cleared) cached = null
        return cleared
    }

    private fun read(roomId: String): DiscardedMessages {
        cached?.takeIf { it.roomId == roomId }?.let { return it }
        val stored = writer.readRecoverable(file(roomId)) { candidate ->
            val plaintext = cipher.decryptArtifact(file(roomId).name, candidate.readBytes()).toString(Charsets.UTF_8)
            val decoded = try {
                Json.decodeFromString<DiscardedMessages>(plaintext)
            } catch (_: SerializationException) {
                throw CiphertextCorruptedException("invalid discarded message list")
            }
            if (decoded.roomId != roomId) throw CiphertextCorruptedException("discarded message list belongs to another room")
            decoded
        }
        return (stored ?: DiscardedMessages(roomId, emptySet())).also { cached = it }
    }

    private fun file(roomId: String): File = File(directory, "discarded-${historyRoomDigest(roomId)}.enc")

    private companion object {
        val FILE_ARTIFACT = Regex("""(discarded-[0-9a-f]{64}\.enc)(?:\.tmp(?:\.write)?|\.bak)?""")
    }
}
