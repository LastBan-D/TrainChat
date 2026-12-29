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
        id in read(roomId).ids || readMarker(roomId, id) != null
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    fun remember(roomId: String, ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return true
        if (directory.exists() && !directory.isDirectory) return false
        val stored = read(roomId)
        val missing = ids.asSequence().distinct().filterNot { it in stored.ids }.toList()
        if (missing.isEmpty()) return true
        if (!directory.isDirectory && !directory.mkdirs()) return false
        for (id in missing) {
            val existing = readMarker(roomId, id)
            if (existing != null) {
                check(existing.id == id) { "discarded marker digest collision" }
                continue
            }
            val marker = DiscardedMessageMarker(roomId, id)
            val target = markerFile(roomId, id)
            val plain = Json.encodeToString(marker).toByteArray(Charsets.UTF_8)
            val bytes = cipher.encryptArtifact(target.name, plain)
            if (!writer.writeAtomic(target, bytes)) return false
        }
        return true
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

    private fun readMarker(roomId: String, id: String): DiscardedMessageMarker? {
        val target = markerFile(roomId, id)
        return writer.readRecoverable(target) { candidate ->
            val plaintext = cipher.decryptArtifact(target.name, candidate.readBytes()).toString(Charsets.UTF_8)
            val decoded = try {
                Json.decodeFromString<DiscardedMessageMarker>(plaintext)
            } catch (_: SerializationException) {
                throw CiphertextCorruptedException("invalid discarded message marker")
            }
            if (decoded.roomId != roomId || decoded.id != id) {
                throw CiphertextCorruptedException("discarded message marker belongs to another record")
            }
            decoded
        }
    }

    private fun file(roomId: String): File = File(directory, "discarded-${historyRoomDigest(roomId)}.enc")

    private fun markerFile(roomId: String, id: String): File = File(
        directory,
        "discarded-${historyRoomDigest(roomId)}-${historyRoomDigest(id)}.enc",
    )

    private companion object {
        val FILE_ARTIFACT = Regex("""(discarded-[0-9a-f]{64}(?:-[0-9a-f]{64})?\.enc)(?:\.tmp(?:\.write)?|\.bak)?""")
    }
}

@kotlinx.serialization.Serializable
private data class DiscardedMessageMarker(val roomId: String, val id: String)
