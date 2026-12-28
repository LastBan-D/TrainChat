package dev.trainchat.data

import dev.trainchat.chat.HistoryLoad
import dev.trainchat.chat.MessageScanCursor
import dev.trainchat.chat.MessageScanPage
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import dev.trainchat.model.hasIncompleteImage
import dev.trainchat.model.isUnreadIncoming
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Encrypted, bounded, per-room history.
 *
 * Layout under [root]:
 *  - `room-<sha256(roomId)>/manifest.enc` — encrypted index (sequence, chunk, flags, attachment refs)
 *  - `chunk-<uuid>.enc` — encrypted bounded chunks of messages without inline photo bytes
 *  - `attachments/att-<sha256(base64)>.enc` — encrypted photo payloads shared by content hash
 *
 * Chunks and attachments are immutable once committed. Every mutation writes a fresh chunk file
 * (copy-on-write) and commits by atomically replacing the manifest. A crash before the manifest
 * replace leaves the previous manifest fully usable; unreferenced files are removed after commit.
 */
/** Lightweight counters for the storage diagnostics instrumentation. */
@Suppress("TooManyFunctions")
internal object RoomStoreDiagnostics {
    private val manifestCacheHits = java.util.concurrent.atomic.AtomicLong()
    private val manifestReads = java.util.concurrent.atomic.AtomicLong()
    private val indexShardsRead = java.util.concurrent.atomic.AtomicLong()
    private val indexShardsWritten = java.util.concurrent.atomic.AtomicLong()
    private val manifestsWritten = java.util.concurrent.atomic.AtomicLong()
    private val chunksRead = java.util.concurrent.atomic.AtomicLong()
    private val chunksWritten = java.util.concurrent.atomic.AtomicLong()
    private val attachmentsRead = java.util.concurrent.atomic.AtomicLong()
    private val attachmentsWritten = java.util.concurrent.atomic.AtomicLong()
    private val filesDeleted = java.util.concurrent.atomic.AtomicLong()
    private val fullCleanupScans = java.util.concurrent.atomic.AtomicLong()

    fun reset() {
        val counters = listOf(
            manifestCacheHits,
            manifestReads,
            indexShardsRead,
            indexShardsWritten,
            manifestsWritten,
            chunksRead,
            chunksWritten,
            attachmentsRead,
            attachmentsWritten,
            filesDeleted,
            fullCleanupScans,
        )
        counters.forEach { it.set(0) }
    }

    fun manifestCacheHit() = manifestCacheHits.incrementAndGet()
    fun manifestRead() = manifestReads.incrementAndGet()
    fun indexShardRead() = indexShardsRead.incrementAndGet()
    fun indexShardWritten() = indexShardsWritten.incrementAndGet()
    fun manifestWritten() = manifestsWritten.incrementAndGet()
    fun chunkRead() = chunksRead.incrementAndGet()
    fun chunkWritten() = chunksWritten.incrementAndGet()
    fun attachmentRead() = attachmentsRead.incrementAndGet()
    fun attachmentWritten() = attachmentsWritten.incrementAndGet()
    fun fileDeleted() = filesDeleted.incrementAndGet()
    fun fullCleanupScan() = fullCleanupScans.incrementAndGet()

    fun snapshot(): Map<String, Long> = linkedMapOf(
        "manifest_cache_hits" to manifestCacheHits.get(),
        "manifest_reads" to manifestReads.get(),
        "index_shards_read" to indexShardsRead.get(),
        "index_shards_written" to indexShardsWritten.get(),
        "manifests_written" to manifestsWritten.get(),
        "chunks_read" to chunksRead.get(),
        "chunks_written" to chunksWritten.get(),
        "attachments_read" to attachmentsRead.get(),
        "attachments_written" to attachmentsWritten.get(),
        "files_deleted" to filesDeleted.get(),
        "full_cleanup_scans" to fullCleanupScans.get(),
    )

    fun delta(before: Map<String, Long>): Map<String, Long> {
        val now = snapshot()
        return now.mapValues { (key, value) -> value - (before[key] ?: 0L) }
    }
}

@Suppress("TooManyFunctions", "LargeClass") // Staged extraction is tracked under section 6.1 of the audit.
internal class BoundedRoomStore(
    private val root: File,
    private val legacyFile: File,
    private val cipher: HistoryFileCipher,
    private val legacyWriter: AtomicFileWriter,
    private val renameDirectory: (File, File) -> Boolean = { from, to ->
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
            true
        } catch (_: Exception) {
            false
        }
    },
    /** Шов для моделирования отказа перечисления каталога: null означает ошибку IO. */
    private val listFiles: (File) -> Array<File>? = { directory -> directory.listFiles() },
    /**
     * Шов для регрессии гонки с уборщиком staging: каталог уже существует,
     * и именно в этой точке параллельная уборка не должна его удалить.
     */
    private val onStagingCreated: (File) -> Unit = {},
    private val manifestWriter: AtomicFileWriter = AtomicFileWriter(),
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val cleanup = RoomArtifactCleanup(listFiles)
    private val migrationPendingRooms = mutableSetOf<String>()
    private var stagingChecked = false

    /** Bounded multi-room index cache: retains recently used rooms (not just one). */
    private val manifestCache = object : LinkedHashMap<String, RoomManifest>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RoomManifest>?): Boolean = size > MAX_CACHED_ROOMS
    }

    @Synchronized
    fun openLatest(roomId: String, limit: Int): HistoryLoad {
        require(limit > 0) { "page limit must be positive" }
        cleanupOrphanedStagingOnce()
        val dir = roomDir(roomId)
        readIndexedPage(dir, roomId, limit, null)?.let { page ->
            clearMigrationState(roomId)
            clearCommittedLegacySource(roomId)
            return page
        }
        val manifest = readManifestIfPresent(roomId, dir)
        if (manifest != null) {
            clearMigrationState(roomId)
            clearCommittedLegacySource(roomId)
            return pageFromManifest(roomId, dir, manifest, limit, beforeSequence = null)
        }
        if (File(dir, MANIFEST + ".bak").exists() || hasRecoverableCopy(File(dir, MANIFEST))) {
            throw IOException("room manifest is unavailable")
        }
        val legacy = resolveLegacySource(roomId)
        if (legacy == null) {
            clearMigrationState(roomId)
            return HistoryLoad.Empty
        }
        return importLegacy(roomId, legacy, limit)
    }

    @Synchronized
    fun loadOlder(roomId: String, beforeCursor: Long, limit: Int): HistoryLoad {
        require(limit > 0) { "page limit must be positive" }
        val dir = roomDir(roomId)
        readIndexedPage(dir, roomId, limit, beforeCursor)?.let { return it }
        val manifest = readManifestIfPresent(roomId, dir) ?: return HistoryLoad.Empty
        return pageFromManifest(roomId, dir, manifest, limit, beforeSequence = beforeCursor)
    }

    @Synchronized
    fun loadRelative(roomId: String, anchorId: String, limit: Int, newer: Boolean): HistoryLoad {
        require(limit > 0) { "page limit must be positive" }
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir) ?: return HistoryLoad.Empty
        val anchor = manifest.positions[anchorId] ?: -1
        if (anchor < 0) return HistoryLoad.Empty
        val from = if (newer) anchor + 1 else (anchor - limit).coerceAtLeast(0)
        val to = if (newer) from + minOf(limit, manifest.entries.size - from) else anchor
        if (from == to) return HistoryLoad.Empty
        val selected = manifest.entries.subList(from, to)
        return HistoryLoad.Loaded(
            messages = loadEntries(roomId, dir, selected),
            oldestCursor = selected.first().seq,
            hasOlder = from > 0,
            totalCount = manifest.entries.size,
            unreadCount = manifest.entries.count { it.unread },
            hasNewer = to < manifest.entries.size,
        )
    }

    @Synchronized
    fun loadAll(roomId: String): HistoryLoad {
        val first = openLatest(roomId, INITIAL_ALL_PAGE)
        if (first !is HistoryLoad.Loaded) return first
        if (!first.hasOlder) return first
        val all = ArrayList<ChatMessage>(maxOf(first.totalCount, first.messages.size))
        all.addAll(first.messages)
        var cursor = first.oldestCursor
        var hasOlder = first.hasOlder
        while (hasOlder && cursor != null) {
            val older = loadOlder(roomId, cursor, INITIAL_ALL_PAGE)
            if (older !is HistoryLoad.Loaded) break
            all.addAll(0, older.messages)
            cursor = older.oldestCursor
            hasOlder = older.hasOlder
        }
        return HistoryLoad.Loaded(
            messages = all,
            migrationPending = first.migrationPending,
            oldestCursor = all.firstOrNull()?.let { findSequence(roomId, it.id) },
            hasOlder = false,
            totalCount = all.size,
            unreadCount = all.count { it.isUnreadIncoming },
        )
    }

    @Synchronized
    fun findById(roomId: String, id: String): ChatMessage? {
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir) ?: return null
        val entry = manifest.positions[id]?.let(manifest.entries::get) ?: return null
        val chunk = readChunk(dir, roomId, entry.chunkId)
        val stored = chunk.messages.firstOrNull { it.message.id == id }
            ?: throw CiphertextCorruptedException("indexed message missing from chunk")
        return materialize(dir, entry, stored)
    }

    @Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "ThrowsCount")
    @Synchronized
    fun upsertMessages(roomId: String, messages: List<ChatMessage>): Boolean {
        if (messages.isEmpty()) return true
        if (roomId in migrationPendingRooms) return false
        val dir = roomDir(roomId)
        val existing = readManifestIfPresent(roomId, dir)
        val manifest = existing ?: RoomManifest(roomId = roomId)
        if (existing == null && (hasQuarantinedManifest(dir) || hasMatchingLegacySource(roomId))) return false
        ensureDir(dir)
        ensureDir(File(dir, ATTACHMENTS))

        val originalChunks = mutableSetOf<String>()
        val entries = RoomIndexSnapshot(manifest.entries)
        val newPositions = mutableMapOf<String, Int>()
        fun positionOf(id: String): Int? = newPositions[id] ?: manifest.positions[id]
        val buckets = mutableMapOf<String, MutableList<StoredMessage>>()
        val dirtyBuckets = mutableSetOf<String>()
        var committed = false
        val writtenChunks = mutableListOf<String>()
        val newlyWrittenAttachments = mutableListOf<String>()
        val verifiedAttachmentSamples = mutableMapOf<String, String>()
        val staleAttachmentCandidates = mutableSetOf<String>()
        var nextSequence = manifest.nextSequence
        var tailKey: String? = entries.lastOrNull()?.chunkId
        var tailPayload = -1

        fun loadBucket(key: String): MutableList<StoredMessage> = buckets.getOrPut(key) {
            // Fresh buckets are inserted in buckets at creation.
            originalChunks += key
            readChunk(dir, roomId, key).messages.toMutableList()
        }

        try {
            for (message in messages) {
                val stored = storeMessage(dir, message, newlyWrittenAttachments, verifiedAttachmentSamples)
                val position = positionOf(message.id)
                if (position != null) {
                    val oldEntry = entries[position]
                    val bucketKey = oldEntry.chunkId
                    val list = loadBucket(bucketKey)
                    val index = list.indexOfFirst { it.message.id == message.id }
                    if (index < 0) throw CiphertextCorruptedException("message ${message.id} is missing from its chunk")
                    list[index] = stored
                    dirtyBuckets += bucketKey
                    entries[position] = entryFor(message, oldEntry.seq, bucketKey, stored.attachmentFile)
                    if (oldEntry.attachmentFile != null && oldEntry.attachmentFile != stored.attachmentFile) {
                        staleAttachmentCandidates += oldEntry.attachmentFile
                    }
                    if (tailKey == bucketKey) tailPayload = -1
                } else {
                    var key = tailKey
                    var list: MutableList<StoredMessage>? = null
                    if (key != null) {
                        val candidate = loadBucket(key)
                        val payload = if (tailPayload >= 0) tailPayload else candidate.sumOf { encodedEstimate(it.message) }
                        if (candidate.size < MAX_MESSAGES_PER_CHUNK &&
                            payload + encodedEstimate(message) <= MAX_CHUNK_PAYLOAD_CHARS
                        ) {
                            list = candidate
                            tailPayload = payload + encodedEstimate(message)
                        } else {
                            tailPayload = -1
                        }
                    }
                    if (list == null) {
                        val freshId = newChunkId()
                        key = freshId
                        val fresh = mutableListOf<StoredMessage>()
                        buckets[freshId] = fresh
                        list = fresh
                        tailKey = freshId
                        tailPayload = encodedEstimate(message)
                    }
                    val chosenKey = key ?: throw CiphertextCorruptedException("missing chunk key")
                    list += stored
                    dirtyBuckets += chosenKey
                    val seq = nextSequence++
                    entries.append(entryFor(message, seq, chosenKey, stored.attachmentFile))
                    newPositions[message.id] = entries.lastIndex
                }
            }

            val remap = mutableMapOf<String, String>()
            for (bucketKey in dirtyBuckets) {
                val contents = buckets[bucketKey] ?: continue
                val physicalId = if (bucketKey in originalChunks) {
                    newChunkId().also { remap[bucketKey] = it }
                } else {
                    bucketKey
                }
                writeChunk(dir, roomId, physicalId, contents)
                writtenChunks += physicalId
            }
            val dirtyShards = mutableSetOf<Long>()
            for (bucket in dirtyBuckets) {
                for (stored in buckets.getValue(bucket)) {
                    val index = positionOf(stored.message.id) ?: continue
                    val entry = entries[index]
                    if (entry.chunkId == bucket) {
                        remap[bucket]?.let { entries[index] = entry.copy(chunkId = it) }
                        dirtyShards += entry.seq / INDEX_ENTRIES_PER_SHARD
                    }
                }
            }
            val updated = manifest.copy(entries = entries, nextSequence = nextSequence)
            if (!writeManifest(dir, updated, manifest, dirtyShards) { committed = true }) {
                throw IOException("manifest commit failed")
            }
            // Only artifacts known to be replaced by this commit are removed; no
            // whole-directory scan is needed for a single-record append or edit.
            finishCommit {
                cleanup.deleteChunks(dir, remap.keys)
                cleanup.deleteUnreferencedAttachments(dir, staleAttachmentCandidates, entries)
            }
            return true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            if (!committed && !hasPendingManifest(dir)) {
                // Fresh chunk ids are unreferenced by the old manifest; committed old chunks stay intact.
                cleanup.deleteChunks(dir, writtenChunks)
                if (newlyWrittenAttachments.isNotEmpty()) {
                    val previous = manifest.entries.mapNotNullTo(mutableSetOf()) { it.attachmentFile }
                    cleanup.deleteNewAttachments(dir, newlyWrittenAttachments, previous)
                }
            }
        }
    }

    @Suppress("ThrowsCount")
    @Synchronized
    fun deleteMessages(roomId: String, ids: Set<String>): Boolean {
        if (ids.isEmpty()) return true
        if (roomId in migrationPendingRooms) return false
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir)
        if (manifest == null) {
            return !hasQuarantinedManifest(dir) && !hasMatchingLegacySource(roomId)
        }
        val removed = manifest.entries.filter { it.id in ids }
        if (removed.isEmpty()) return true
        val remaining = manifest.entries.filterNot { it.id in ids }
        val remainingByChunk = remaining.groupBy { it.chunkId }
        val affected = removed.map { it.chunkId }.toSet()
        val rewritten = mutableMapOf<String, String>()
        var committed = false
        val newlyWritten = mutableListOf<String>()
        val entries = mutableListOf<IndexEntry>()
        try {
            for (chunkId in affected) {
                val left = remainingByChunk[chunkId].orEmpty()
                if (left.isEmpty()) continue
                val raw = readChunk(dir, roomId, chunkId).messages
                val keptIds = left.map { it.id }.toSet()
                val kept = raw.filter { it.message.id in keptIds }
                if (kept.map { it.message.id }.toSet() != keptIds) {
                    throw CiphertextCorruptedException("chunk $chunkId is incomplete")
                }
                val newId = newChunkId()
                rewritten[chunkId] = newId
                newlyWritten += newId
                writeChunk(dir, roomId, newId, kept)
            }
            for (entry in remaining) {
                val mapped = rewritten[entry.chunkId] ?: entry.chunkId
                entries += entry.copy(chunkId = mapped)
            }
            // Keep entry lookups deterministic even if the old manifest order differed.
            entries.sortBy { it.seq }
            if (entries.size != remaining.size) throw CiphertextCorruptedException("entry index mismatch")
            val updated = manifest.copy(entries = entries)
            if (!writeManifest(dir, updated) { committed = true }) throw IOException("manifest commit failed")
            finishCommit {
                cleanup.deleteChunks(dir, affected)
                cleanup.deleteUnreferencedAttachments(dir, removed.mapNotNullTo(mutableSetOf()) { it.attachmentFile }, entries)
            }
            return true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            if (!committed && !hasPendingManifest(dir)) {
                cleanup.deleteChunks(dir, newlyWritten)
            }
        }
    }

    @Synchronized
    fun markAllRead(roomId: String): Boolean = markRead(roomId, ids = null)

    /** [ids] == null — вся комната; иначе только перечисленные (неполные фото не трогаем). */
    @Suppress("ThrowsCount")
    @Synchronized
    fun markRead(roomId: String, ids: Set<String>?): Boolean {
        if (roomId in migrationPendingRooms) return false
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir)
        if (manifest == null) {
            return !hasQuarantinedManifest(dir) && !hasMatchingLegacySource(roomId)
        }
        // A room-wide read action must not mark an incomplete photo header read:
        // its indicator lives in the manifest index, so this holds for pages
        // that are not currently loaded into memory.
        val targets = manifest.entries.filter {
            it.unread && !it.pendingImage && (ids == null || it.id in ids)
        }
        if (targets.isEmpty()) return true
        val targetsByChunk = targets.groupBy { it.chunkId }
        val rewritten = mutableMapOf<String, String>()
        var committed = false
        val newlyWritten = mutableListOf<String>()
        try {
            for ((chunkId, entries) in targetsByChunk) {
                val targetIds = entries.map { it.id }.toSet()
                val raw = readChunk(dir, roomId, chunkId).messages
                val missingIds = targetIds.toMutableSet()
                val updatedMessages = raw.map { stored ->
                    if (missingIds.remove(stored.message.id)) {
                        stored.copy(message = stored.message.copy(status = MessageStatus.Read))
                    } else {
                        stored
                    }
                }
                if (missingIds.isNotEmpty()) throw CiphertextCorruptedException("chunk lacks indexed unread messages")
                val newId = newChunkId()
                rewritten[chunkId] = newId
                newlyWritten += newId
                writeChunk(dir, roomId, newId, updatedMessages)
            }
            // A rewritten encrypted chunk contains both the read targets and
            // any already-read neighbours. Every index row must point at the
            // replacement, or old ciphertext remains live and duplicates data.
            val updatedEntries = manifest.entries.map { entry ->
                val rewrittenChunk = rewritten[entry.chunkId]
                val isTarget = entry.unread && !entry.pendingImage && (ids == null || entry.id in ids)
                if (isTarget || rewrittenChunk != null) {
                    // Соседи по переписанному чанку не-цели сохраняют unread:
                    // иначе частичный markRead молча помечает их прочитанными
                    // в манифесте при живом статусе Delivered в записи.
                    entry.copy(
                        unread = if (isTarget) false else entry.unread,
                        read = if (isTarget) true else entry.read,
                        chunkId = rewrittenChunk ?: entry.chunkId,
                    )
                } else {
                    entry
                }
            }
            val updated = manifest.copy(entries = updatedEntries)
            if (!writeManifest(dir, updated) { committed = true }) throw IOException("manifest commit failed")
            finishCommit {
                cleanup.deleteChunks(dir, rewritten.keys)
            }
            return true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            if (!committed && !hasPendingManifest(dir)) {
                cleanup.deleteChunks(dir, newlyWritten)
            }
        }
    }

    @Synchronized
    fun findRetryableMine(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String? = null,
    ): List<ChatMessage> = retryCandidates(roomId, sinceMillis, recipientKey, includeAttachments = true)

    @Synchronized
    fun findRetryableIds(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
    ): List<String> = retryCandidates(roomId, sinceMillis, recipientKey, includeAttachments = false).map { it.id }

    @Synchronized
    fun findRetryableIdsPage(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
        after: MessageScanCursor?,
        limit: Int,
    ): MessageScanPage<String> {
        val pageSize = limit.coerceIn(1, MAX_RECOVERY_SCAN_PAGE_SIZE)
        val manifest = readManifestIfPresent(roomId, roomDir(roomId)) ?: return MessageScanPage(emptyList(), null)
        val candidates = manifest.entries.asSequence()
            .filter { it.isRetryCandidate(sinceMillis, recipientKey) }
            .filter { after == null || it.sentAtMillis > after.sentAtMillis || it.sentAtMillis == after.sentAtMillis && it.id > after.id }
            .sortedWith(compareBy<IndexEntry> { it.sentAtMillis }.thenBy { it.id })
            .take(pageSize + 1)
            .toList()
        val hasMore = candidates.size > pageSize
        val page = candidates.take(pageSize)
        val retryable = setOf(MessageStatus.Failed, MessageStatus.Sending, MessageStatus.Sent, MessageStatus.Delivered)
        val chunks = page.groupBy { it.chunkId }.mapValues { (chunkId, _) ->
            readChunk(roomDir(roomId), roomId, chunkId).messages.associateBy { it.message.id }
        }
        val ids = page.mapNotNull { entry ->
            val stored = chunks[entry.chunkId]?.get(entry.id)
            if (stored == null) {
                if (entry.hasRetryFlag) throw CiphertextCorruptedException("retry record missing from chunk")
                null
            } else {
                entry.id.takeIf { stored.message.status in retryable }
            }
        }
        return MessageScanPage(
            items = ids,
            nextCursor = page.lastOrNull()?.takeIf { hasMore }?.let { MessageScanCursor(it.sentAtMillis, it.id) },
        )
    }

    private fun retryCandidates(
        roomId: String,
        sinceMillis: Long,
        recipientKey: String?,
        includeAttachments: Boolean,
    ): List<ChatMessage> {
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir) ?: return emptyList()
        val candidates = manifest.entries.filter { it.isRetryCandidate(sinceMillis, recipientKey) }
        if (candidates.isEmpty()) return emptyList()
        val retryable = setOf(
            MessageStatus.Failed,
            MessageStatus.Sending,
            MessageStatus.Sent,
            MessageStatus.Delivered,
        )
        val byChunk = candidates.groupBy { it.chunkId }
        val result = mutableListOf<ChatMessage>()
        for ((chunkId, entries) in byChunk) {
            val storedById = readChunk(dir, roomId, chunkId).messages.associateBy { it.message.id }
            for (entry in entries.sortedBy { it.seq }) {
                val stored = storedById[entry.id]
                if (stored == null) {
                    if (entry.hasRetryFlag) {
                        throw CiphertextCorruptedException("retry record missing from chunk")
                    }
                    continue
                }
                if (stored.message.status in retryable) {
                    result += if (includeAttachments) materialize(dir, entry, stored) else stored.message
                }
            }
        }
        return result.sortedBy { it.sentAtMillis }
    }

    /** Read receipts that can be replayed after reconnect without loading the whole page window. */
    @Suppress("NestedBlockDepth", "ComplexCondition")
    @Synchronized
    fun findReadReceiptTargets(roomId: String): List<Pair<String, String>> {
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir) ?: return emptyList()
        val result = mutableListOf<Pair<String, String>>()
        manifest.entries.forEach { entry ->
            val sender = entry.senderId
            if (!entry.mine && entry.read && !entry.pendingImage && !sender.isNullOrBlank()) {
                result += entry.id to sender
            }
        }
        // Old manifests did not store the read/sender flags in the index: inspect
        // legacy rows once to find Read incoming records that lack the fast-path flags.
        val legacyCandidates = manifest.entries.filter {
            !it.mine &&
                !it.pendingImage &&
                it.senderId == null &&
                (it.read || !it.unread)
        }
        if (legacyCandidates.isNotEmpty()) {
            val byChunk = legacyCandidates.groupBy { it.chunkId }
            for ((chunkId, entries) in byChunk) {
                val storedById = readChunk(dir, roomId, chunkId).messages.associateBy { it.message.id }
                for (entry in entries) {
                    val stored = storedById[entry.id] ?: continue
                    val message = materialize(dir, entry, stored)
                    if (!message.isMine &&
                        !message.isSystem &&
                        message.status == MessageStatus.Read &&
                        !message.hasIncompleteImage
                    ) {
                        message.senderId?.takeIf { it.isNotBlank() }?.let { result += message.id to it }
                    }
                }
            }
        }
        return result.distinctBy { it.first }
    }

    @Synchronized
    fun findReadReceiptTargetsPage(
        roomId: String,
        after: MessageScanCursor?,
        limit: Int,
    ): MessageScanPage<Pair<String, String>> {
        val pageSize = limit.coerceIn(1, MAX_RECOVERY_SCAN_PAGE_SIZE)
        val manifest = readManifestIfPresent(roomId, roomDir(roomId)) ?: return MessageScanPage(emptyList(), null)
        val candidates = manifest.entries.asSequence()
            .filter { entry ->
                (!entry.mine && entry.read && !entry.pendingImage && !entry.senderId.isNullOrBlank()) ||
                    (!entry.mine && !entry.pendingImage && entry.senderId == null && (entry.read || !entry.unread))
            }
            .filter { after == null || it.sentAtMillis > after.sentAtMillis || it.sentAtMillis == after.sentAtMillis && it.id > after.id }
            .sortedWith(compareBy<IndexEntry> { it.sentAtMillis }.thenBy { it.id })
            .take(pageSize + 1)
            .toList()
        val hasMore = candidates.size > pageSize
        val page = candidates.take(pageSize)
        val legacyChunks = page.filter { it.senderId.isNullOrBlank() }
            .groupBy { it.chunkId }
            .mapValues { (chunkId, _) ->
                readChunk(roomDir(roomId), roomId, chunkId).messages.associateBy { it.message.id }
            }
        val targets = page.mapNotNull { entry ->
            val sender = entry.senderId?.takeIf { it.isNotBlank() } ?: legacyChunks[entry.chunkId]
                ?.get(entry.id)
                ?.message
                ?.takeIf {
                    !it.isMine && !it.isSystem && it.status == MessageStatus.Read && !it.hasIncompleteImage
                }
                ?.senderId
                ?.takeIf { it.isNotBlank() }
            sender?.let { entry.id to it }
        }
        return MessageScanPage(
            items = targets,
            nextCursor = page.lastOrNull()?.takeIf { hasMore }?.let { MessageScanCursor(it.sentAtMillis, it.id) },
        )
    }

    @Synchronized
    fun unreadCount(roomId: String): Int? {
        if (roomId in migrationPendingRooms) return null
        val manifest = readManifestIfPresent(roomId, roomDir(roomId))
        if (manifest == null) return if (hasMatchingLegacySource(roomId)) null else 0
        return manifest.entries.count { it.unread }
    }

    @Synchronized
    fun unreadIncompleteIds(roomId: String): List<String> {
        val manifest = readManifestIfPresent(roomId, roomDir(roomId)) ?: return emptyList()
        return manifest.entries.filter { it.unread && it.pendingImage }.map { it.id }
    }

    /** Unread incoming records whose photo is still an incomplete header. */
    @Synchronized
    fun unreadIncompleteCount(roomId: String): Int? {
        if (roomId in migrationPendingRooms) return null
        val manifest = readManifestIfPresent(roomId, roomDir(roomId))
        if (manifest == null) return if (hasMatchingLegacySource(roomId)) null else 0
        return manifest.entries.count { it.unread && it.pendingImage }
    }

    /** Replaces the whole room with bounded chunks; used for initial import/measurement. */
    @Suppress("ThrowsCount", "CyclomaticComplexMethod")
    @Synchronized
    fun replaceAll(roomId: String, messages: List<ChatMessage>): Boolean {
        if (roomId in migrationPendingRooms) return false
        val ids = HashSet<String>(messages.size)
        if (messages.any { !ids.add(it.id) }) return false
        val dir = roomDir(roomId)
        val previous = if (dir.exists()) readManifestIfPresent(roomId, dir) else null
        if (dir.exists() && previous == null && hasQuarantinedManifest(dir)) return false
        if (previous == null && hasMatchingLegacySource(roomId)) return false
        ensureDir(root)
        ensureDir(dir)
        ensureDir(File(dir, ATTACHMENTS))
        val oldAttachments = previous?.entries?.mapNotNullTo(mutableSetOf()) { it.attachmentFile }.orEmpty()
        var committed = false
        val newChunkIds = mutableListOf<String>()
        val newAttachments = mutableListOf<String>()
        val attachmentSamples = mutableMapOf<String, String>()
        val entries = mutableListOf<IndexEntry>()
        var sequence = 0L
        try {
            var chunkId = newChunkId()
            newChunkIds += chunkId
            var chunk = mutableListOf<StoredMessage>()
            var chunkPayload = 0
            var chunkTouched = false
            var pendingChunks = mutableListOf<Pair<String, List<StoredMessage>>>()

            fun flushChunk() {
                if (chunkTouched) {
                    pendingChunks += chunkId to chunk
                    chunkTouched = false
                }
            }
            for (message in messages) {
                val stored = storeMessage(dir, message, newAttachments, attachmentSamples)
                val attachment = stored.attachmentFile
                if (attachment != null && message.imageBase64 != null) {
                    attachmentSamples.putIfAbsent(attachment, message.imageBase64)
                }
                val estimate = encodedEstimate(message)
                if (chunk.isNotEmpty() &&
                    (chunk.size >= MAX_MESSAGES_PER_CHUNK || chunkPayload + estimate > MAX_CHUNK_PAYLOAD_CHARS)
                ) {
                    flushChunk()
                    chunkId = newChunkId()
                    newChunkIds += chunkId
                    chunk = mutableListOf()
                    chunkPayload = 0
                }
                chunk += stored
                chunkTouched = true
                chunkPayload += estimate
                entries += entryFor(message, sequence++, chunkId, stored.attachmentFile)
            }
            flushChunk()
            for ((id, items) in pendingChunks) {
                writeChunk(dir, roomId, id, items)
                if (readChunk(dir, roomId, id).messages != items) throw IOException("replacement chunk verification failed")
            }
            for ((name, image) in attachmentSamples) {
                if (readAttachment(dir, name) != image) throw IOException("replacement attachment verification failed")
            }
            val manifest = RoomManifest(roomId = roomId, nextSequence = sequence, entries = entries)
            if (!writeManifest(dir, manifest) { committed = true }) throw IOException("manifest commit failed")
            finishCommit {
                cleanup.removeUnreferenced(dir, manifestCache[roomDigest(manifest.roomId)] ?: manifest)
            }
            return true
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return false
        } finally {
            if (!committed && !hasPendingManifest(dir)) {
                cleanup.deleteChunks(dir, newChunkIds)
                cleanup.deleteNewAttachments(dir, newAttachments, oldAttachments)
            }
        }
    }

    @Synchronized
    fun roomHasData(roomId: String): Boolean {
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir) ?: return false
        return manifest.entries.isNotEmpty()
    }

    @Synchronized
    fun clearAll(rememberDiscarded: (String, Collection<String>) -> Boolean = { _, _ -> true }): Boolean {
        if (!root.exists()) return true
        // null означает ошибку перечисления: пустой список здесь означал бы
        // «очищать нечего» и дал бы ложный успех при сохранившихся данных.
        val children = listFiles(root) ?: return false
        for (dir in children.filter { ROOM_DIRECTORY.matches(it.name) && !STAGING_DIRECTORY.matches(it.name) }) {
            val manifest = readManifestForClear(dir) ?: continue
            if (!rememberDiscarded(manifest.roomId, manifest.entries.map { it.id })) return false
        }
        var ok = true
        for (child in children) {
            val name = child.name
            val knownDirectory = ROOM_DIRECTORY.matches(name)
            val knownFile = ROOM_FILE_ARTIFACT.matches(name)
            if (!knownDirectory && !knownFile) continue
            if (!cleanup.deleteRecursively(child)) ok = false
        }
        migrationPendingRooms.clear()
        manifestCache.clear()
        return ok
    }

    @Suppress("TooGenericExceptionCaught")
    private fun readManifestForClear(dir: File): RoomManifest? = try {
        val target = File(dir, MANIFEST)
        val room = sequenceOf(target, manifestWriter.pending(target))
            .filter(File::isFile)
            .mapNotNull(::readPageRoot)
            .firstOrNull { roomDir(it.roomId) == dir }
        room?.let { readManifestIfPresent(it.roomId, dir) }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Explicit clear also removes histories that cannot be read or recovered.
        null
    }

    @Suppress("ReturnCount", "ThrowsCount", "TooGenericExceptionCaught", "SwallowedException")
    private fun importLegacy(roomId: String, source: File, limit: Int): HistoryLoad {
        clearMigrationState(roomId)
        val sourceWriter = if (source == legacyFile) legacyWriter else AtomicFileWriter()
        val target = roomDir(roomId)
        val staging = File(root, "room-${roomDigest(roomId)}.staging-${UUID.randomUUID()}")
        // Регистрация строго до создания каталога: как только staging виден
        // перечислению, параллельная уборка обязана считать его активным.
        activeStaging.add(staging.absolutePath)
        try {
            // Validate room binding before the first staging write. The reader
            // streams and authenticates the whole file, so an unbound legacy
            // array can never be adopted into whichever room opens first.
            val sourceDocument = sourceWriter.readRecoverable(source) { candidate ->
                if (candidate.length() < EncryptedFileFormat.LEGACY_MIN_BYTES) {
                    throw CiphertextCorruptedException("truncated legacy history")
                }
                candidate.inputStream().use { encrypted ->
                    LegacyHistoryReader(json, cipher.decryptingStream(encrypted)).readHeaderOnly()
                }
            } ?: return HistoryLoad.Empty
            if (sourceDocument.roomId != roomId) return HistoryLoad.Empty
            try {
                ensureDir(root)
                ensureDir(staging)
                ensureDir(File(staging, ATTACHMENTS))
            } catch (error: Exception) {
                throw StagingFailureException(error)
            }
            onStagingCreated(staging)
            // Регистрация уже выполнена до создания каталога: параллельная
            // уборка в этом процессе не должна принять его за осиротевший.
            val document = sourceWriter.readRecoverable(source) { candidate ->
                if (candidate.length() < EncryptedFileFormat.LEGACY_MIN_BYTES) {
                    throw CiphertextCorruptedException("truncated legacy history")
                }
                candidate.inputStream().use { encrypted ->
                    val plain = cipher.decryptingStream(encrypted)
                    val stagingImport = StagingImport(roomId, staging)
                    val parsed = LegacyHistoryReader(json, plain, expectedRoomId = roomId).readDocument { message ->
                        stagingImport.append(message)
                    }
                    if (parsed.messageCount != stagingImport.count) {
                        throw StagingFailureException(IOException("staged record count mismatch"))
                    }
                    stagingImport.finish()
                    parsed
                }
            } ?: run {
                cleanup.deleteRecursively(staging)
                return HistoryLoad.Empty
            }
            if (document.roomId != roomId) throw LegacyRoomMismatchException()
            if (target.exists()) {
                // Another process or an earlier incomplete attempt created the active directory.
                val existing = readManifestIfPresent(roomId, target)
                if (existing != null) {
                    cleanup.deleteRecursively(staging)
                    clearMigrationState(roomId)
                    clearLegacySource(source)
                    return pageFromManifest(roomId, target, existing, limit, null)
                }
                cleanup.deleteRecursively(target)
            }
            if (!renameDirectory(staging, target)) throw StagingFailureException(IOException("staging commit failed"))
            clearLegacySource(source)
            clearMigrationState(roomId)
            val manifest = readManifestIfPresent(roomId, target) ?: return HistoryLoad.Empty
            return pageFromManifest(roomId, target, manifest, limit, null)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            cleanup.deleteRecursively(staging)
            throw cancelled
        } catch (mismatch: LegacyRoomMismatchException) {
            cleanup.deleteRecursively(staging)
            return HistoryLoad.Empty
        } catch (failure: StagingFailureException) {
            cleanup.deleteRecursively(staging)
            clearMigrationState(roomId)
            // Keep the room usable after a storage or atomic-rename failure.
            // Replay the authenticated legacy stream into a bounded tail page;
            // the source remains intact and writes stay pending until a later
            // migration retry commits the full history.
            return readLegacyTail(sourceWriter, source, roomId, limit)
        } catch (_: OutOfMemoryError) {
            cleanup.deleteRecursively(staging)
            return HistoryLoad.Error
        } catch (error: Exception) {
            cleanup.deleteRecursively(staging)
            throw error
        } finally {
            activeStaging.remove(staging.absolutePath)
        }
    }

    @Suppress("ThrowsCount", "TooGenericExceptionCaught", "SwallowedException")
    private fun readLegacyTail(
        sourceWriter: AtomicFileWriter,
        source: File,
        roomId: String,
        limit: Int,
    ): HistoryLoad {
        val tail = ArrayDeque<ChatMessage>(limit)
        return try {
            val document = sourceWriter.readRecoverable(source) { candidate ->
                if (candidate.length() < EncryptedFileFormat.LEGACY_MIN_BYTES) {
                    throw CiphertextCorruptedException("truncated legacy history")
                }
                candidate.inputStream().use { encrypted ->
                    LegacyHistoryReader(json, cipher.decryptingStream(encrypted), expectedRoomId = roomId)
                        .readDocument { message ->
                            if (tail.size == limit) tail.removeFirst()
                            tail.addLast(message)
                        }
                }
            } ?: return HistoryLoad.Empty
            if (document.roomId != roomId) return HistoryLoad.Empty
            val messages = tail.toList()
            // The legacy source is still authoritative until a later migration
            // commits. Keep mutations disabled instead of reporting false success.
            migrationPendingRooms += roomId
            HistoryLoad.Loaded(
                messages = messages,
                migrationPending = true,
                // The legacy tail has no paged cursor to continue from: never
                // advertise older pages that loadOlder cannot resolve.
                oldestCursor = null,
                hasOlder = false,
                totalCount = document.messageCount,
                unreadCount = messages.count { it.isUnreadIncoming },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (mismatch: LegacyRoomMismatchException) {
            HistoryLoad.Empty
        } catch (unsupported: UnsupportedRoomHistoryException) {
            HistoryLoad.Unsupported(unsupported.version)
        } catch (_: Exception) {
            HistoryLoad.Error
        } catch (_: OutOfMemoryError) {
            HistoryLoad.Error
        }
    }

    private fun clearMigrationState(roomId: String) {
        migrationPendingRooms.remove(roomId)
    }

    /** Writes chunks and attachments into staging, verifying each stored artifact before continuing. */
    @Suppress("TooManyFunctions", "ThrowsCount", "TooGenericExceptionCaught", "SwallowedException")
    private inner class StagingImport(
        private val roomId: String,
        private val dir: File,
    ) {
        private val entries = mutableListOf<IndexEntry>()
        private val messageIds = mutableSetOf<String>()
        private val attachmentSamples = mutableMapOf<String, String>()
        private var sequence = 0L
        private var chunkId = newChunkId()
        private val chunk = mutableListOf<StoredMessage>()
        private var chunkPayload = 0
        var count = 0
            private set

        fun append(message: ChatMessage) {
            count++
            // Legacy snapshots with duplicate IDs cannot form a valid index.
            if (!messageIds.add(message.id)) return
            try {
                val stored = storeMessage(dir, message, mutableListOf(), attachmentSamples)
                val estimate = encodedEstimate(message)
                if (chunk.isNotEmpty() &&
                    (chunk.size >= MAX_MESSAGES_PER_CHUNK || chunkPayload + estimate > MAX_CHUNK_PAYLOAD_CHARS)
                ) {
                    flushChunk()
                }
                chunk += stored
                chunkPayload += estimate
                entries += entryFor(message, sequence++, chunkId, stored.attachmentFile)
            } catch (failure: Exception) {
                throw StagingFailureException(failure)
            } catch (failure: OutOfMemoryError) {
                throw StagingFailureException(failure)
            }
        }

        fun finish() {
            try {
                flushChunk()
                val manifest = RoomManifest(roomId = roomId, nextSequence = sequence, entries = entries)
                if (!writeManifest(dir, manifest)) throw IOException("manifest commit failed")
                val staged = readManifestIfPresent(roomId, dir)
                if (staged?.roomId != manifest.roomId ||
                    staged.entries != manifest.entries ||
                    staged.nextSequence != manifest.nextSequence
                ) {
                    throw IOException("staged manifest verification failed")
                }
            } catch (failure: Exception) {
                throw StagingFailureException(failure)
            } catch (failure: OutOfMemoryError) {
                throw StagingFailureException(failure)
            }
        }

        private fun flushChunk() {
            if (chunk.isEmpty()) return
            try {
                writeChunk(dir, roomId, chunkId, chunk)
                if (readChunk(dir, roomId, chunkId).messages != chunk) throw IOException("staged chunk verification failed")
            } catch (failure: Exception) {
                throw StagingFailureException(failure)
            } catch (failure: OutOfMemoryError) {
                throw StagingFailureException(failure)
            }
            chunk.clear()
            chunkId = newChunkId()
            chunkPayload = 0
        }
    }

    /** New manifests carry totals so paging need only deserialize intersecting shards. */
    @Suppress("ThrowsCount")
    private fun readIndexedPage(dir: File, roomId: String, limit: Int, before: Long?): HistoryLoad? {
        if (manifestCache.containsKey(roomDigest(roomId))) return null
        val file = File(dir, MANIFEST)
        if (!file.isFile) return null
        val root = readPageRoot(file) ?: return null
        if (!hasPageTotals(root, roomId)) return null
        val chunks = root.indexShards.sortedByDescending { it.bucket }
        val selected = chunks.asSequence()
            .filter { before == null || it.bucket <= before / INDEX_ENTRIES_PER_SHARD }
            .flatMap { readIndexShard(dir, roomId, it).asReversed().asSequence() }
            .filter { before == null || it.seq < before }
            .take(limit.coerceAtMost(Int.MAX_VALUE - 1) + 1)
            .toList()
        if (selected.isEmpty()) return HistoryLoad.Empty
        val hasOlder = selected.size > limit
        val page = selected.take(limit).asReversed()
        return HistoryLoad.Loaded(
            messages = loadEntries(roomId, dir, page),
            oldestCursor = page.first().seq,
            hasOlder = hasOlder,
            totalCount = chunks.sumOf { it.entryCount },
            unreadCount = chunks.sumOf { checkNotNull(it.unreadCount) },
        )
    }

    @Suppress("TooGenericExceptionCaught") // Classification of cipher/provider failures must not swallow corruption.
    private fun readPageRoot(file: File): RoomManifest? = try {
        val path = artifactPath(checkNotNull(file.parentFile), MANIFEST)
        json.decodeFromString<RoomManifest>(cipher.decryptArtifact(path, file.readBytes()).toString(Charsets.UTF_8))
    } catch (_: SerializationException) {
        null // Let the recoverable reader handle the primary and sidecars.
    } catch (error: Throwable) {
        // AEADBadTagException/BadPaddingException и прочие повреждения шифротекста
        // должны попасть в штатное восстановление из .tmp/.bak, а не мимо него.
        if (error.isCorruptCiphertext()) null else throw error
    }

    private fun pageFromManifest(
        roomId: String,
        dir: File,
        manifest: RoomManifest,
        limit: Int,
        beforeSequence: Long?,
    ): HistoryLoad {
        if (manifest.roomId != roomId) throw CiphertextCorruptedException("room manifest belongs to another room")
        val eligible = if (beforeSequence == null) {
            manifest.entries
        } else {
            manifest.entries.filter { it.seq < beforeSequence }
        }
        if (eligible.isEmpty()) return HistoryLoad.Empty
        val selected = eligible.takeLast(limit)
        val messages = loadEntries(roomId, dir, selected)
        return HistoryLoad.Loaded(
            messages = messages,
            oldestCursor = selected.first().seq,
            hasOlder = eligible.size > selected.size,
            totalCount = manifest.entries.size,
            unreadCount = manifest.entries.count { it.unread },
        )
    }

    private fun loadEntries(roomId: String, dir: File, entries: List<IndexEntry>): List<ChatMessage> {
        if (entries.isEmpty()) return emptyList()
        val loaded = HashMap<String, ChatMessage>(entries.size)
        for ((chunkId, chunkEntries) in entries.groupBy { it.chunkId }) {
            val stored = readChunk(dir, roomId, chunkId).messages.associateBy { it.message.id }
            for (entry in chunkEntries) {
                val record = stored[entry.id] ?: throw CiphertextCorruptedException("chunk $chunkId lacks ${entry.id}")
                loaded[entry.id] = materialize(dir, entry, record)
            }
        }
        return entries.map { loaded.getValue(it.id) }
    }

    private fun materialize(dir: File, entry: IndexEntry, stored: StoredMessage): ChatMessage {
        val attachment = entry.attachmentFile ?: stored.attachmentFile
        if (entry.attachmentFile != stored.attachmentFile) {
            throw CiphertextCorruptedException("attachment index mismatch for ${entry.id}")
        }
        val base = stored.message
        val materialized = if (attachment == null) {
            base.copy(imageBase64 = null)
        } else {
            base.copy(imageBase64 = readAttachment(dir, attachment))
        }
        // Unified completeness predicate: an incomplete photo header is never Read.
        return if (materialized.hasIncompleteImage && materialized.status == MessageStatus.Read) {
            materialized.copy(status = MessageStatus.Delivered)
        } else {
            materialized
        }
    }

    private fun findSequence(roomId: String, id: String): Long? {
        val dir = roomDir(roomId)
        val manifest = readManifestIfPresent(roomId, dir) ?: return null
        return manifest.positions[id]?.let { manifest.entries[it].seq }
    }

    @Suppress("ThrowsCount")
    private fun readManifestIfPresent(roomId: String, dir: File): RoomManifest? {
        if (".staging-" !in dir.name) {
            manifestCache[roomDigest(roomId)]?.let { cached ->
                if (cached.roomId == roomId) {
                    RoomStoreDiagnostics.manifestCacheHit()
                    return cached
                }
            }
        }
        val target = File(dir, MANIFEST)
        if (!hasRecoverableCopy(target)) return null
        val manifest = manifestWriter.readRecoverable(target) { candidate ->
            val bytes = candidate.readBytes()
            val plain = cipher.decryptArtifact(artifactPath(dir, MANIFEST), bytes).toString(Charsets.UTF_8)
            val stored = try {
                json.decodeFromString<RoomManifest>(plain)
            } catch (_: SerializationException) {
                throw CiphertextCorruptedException("invalid room manifest")
            }
            if (stored.schemaVersion !in SUPPORTED_ROOM_SCHEMAS) {
                throw UnsupportedRoomHistoryException(stored.schemaVersion)
            }
            if (stored.roomId != roomId) {
                throw CiphertextCorruptedException("room manifest belongs to another room")
            }
            if (stored.schemaVersion == SHARDED_ROOM_SCHEMA_VERSION && stored.indexShards.any(::invalidIndexShardReference)) {
                throw CiphertextCorruptedException("invalid room index shard reference")
            }
            val entries = if (stored.schemaVersion == SHARDED_ROOM_SCHEMA_VERSION) {
                if (stored.entries.isNotEmpty()) throw CiphertextCorruptedException("sharded manifest contains inline entries")
                if (stored.indexShards.map { it.bucket }.toSet().size != stored.indexShards.size) {
                    throw CiphertextCorruptedException("room manifest has duplicate index shards")
                }
                stored.indexShards.sortedBy { it.bucket }.flatMap { shard -> readIndexShard(dir, stored.roomId, shard) }
            } else {
                stored.entries
            }
            if (entries.any { it.id.isBlank() || it.chunkId.isBlank() }) {
                throw CiphertextCorruptedException("invalid room index fields")
            }
            if (entries.zipWithNext().any { (a, b) -> a.seq >= b.seq }) {
                throw CiphertextCorruptedException("room manifest sequence is not ordered")
            }
            if (entries.map { it.id }.toSet().size != entries.size) {
                throw CiphertextCorruptedException("room manifest has duplicate ids")
            }
            if (stored.schemaVersion == SHARDED_ROOM_SCHEMA_VERSION &&
                stored.indexShards.sumOf { it.entryCount } != entries.size
            ) {
                throw CiphertextCorruptedException("room index shard count mismatch")
            }
            if (entries.isNotEmpty() && stored.nextSequence <= entries.last().seq) {
                throw CiphertextCorruptedException("room manifest sequence watermark is stale")
            }
            stored.copy(entries = entries)
        }
        if (manifest != null && ".staging-" !in dir.name) {
            RoomStoreDiagnostics.manifestRead()
            cacheManifest(manifest)
        }
        return manifest
    }

    @Suppress("ThrowsCount")
    private fun readIndexShard(dir: File, roomId: String, reference: IndexShardRef): List<IndexEntry> {
        val file = File(dir, "index-${reference.id}.enc")
        RoomStoreDiagnostics.indexShardRead()
        val plaintext = cipher.decryptArtifact(artifactPath(dir, file.name), file.readBytes())
        if (sha256Hex(plaintext) != reference.sha256) throw CiphertextCorruptedException("room index shard digest mismatch")
        val shard = try {
            json.decodeFromString<StoredIndexShard>(plaintext.toString(Charsets.UTF_8))
        } catch (_: SerializationException) {
            throw CiphertextCorruptedException("invalid room index shard")
        }
        if (!isIndexShardConsistent(shard, roomId, reference)) {
            throw CiphertextCorruptedException("room index shard metadata mismatch")
        }
        return shard.entries
    }

    private fun cacheManifest(manifest: RoomManifest) {
        manifestCache[roomDigest(manifest.roomId)] = manifest
    }

    @Suppress("ThrowsCount")
    private fun writeManifest(
        dir: File,
        manifest: RoomManifest,
        previous: RoomManifest? = null,
        dirtyShards: Set<Long>? = null,
        onCommitted: () -> Unit = {},
    ): Boolean {
        val createdShards = mutableListOf<File>()
        val oldRefs = manifest.indexShards.associateBy { it.bucket }
        val hadPendingManifest = hasPendingManifest(dir)
        val root = try {
            val incremental = dirtyShards != null && oldRefs.isNotEmpty()
            val oldEntries = if (incremental) {
                emptyMap()
            } else {
                manifestCache[roomDigest(manifest.roomId)]?.entries.orEmpty().groupBy { it.seq / INDEX_ENTRIES_PER_SHARD }
            }
            val groups = if (incremental) {
                checkNotNull(dirtyShards).associateWith { bucket ->
                    manifest.shardEntries(bucket)
                }
            } else {
                manifest.entries.groupBy { it.seq / INDEX_ENTRIES_PER_SHARD }
            }
            val changed = groups.map { (bucket, entries) ->
                val old = oldRefs[bucket]
                if (old != null && entries == oldEntries[bucket]) {
                    return@map old.copy(unreadCount = entries.count { it.unread })
                }
                val payload = json.encodeToString(
                    StoredIndexShard(roomId = manifest.roomId, bucket = bucket, entries = entries),
                ).toByteArray(Charsets.UTF_8)
                val digest = sha256Hex(payload)
                if (old != null && old.entryCount == entries.size && old.sha256 == digest) {
                    old.copy(unreadCount = entries.count { it.unread })
                } else {
                    val id = newChunkId()
                    val target = File(dir, "index-$id.enc")
                    val encrypted = cipher.encryptArtifact(artifactPath(dir, target.name), payload)
                    if (!AtomicFileWriter().writeAtomic(target, encrypted)) throw IOException("index shard write failed")
                    createdShards += target
                    RoomStoreDiagnostics.indexShardWritten()
                    IndexShardRef(bucket, id, entries.size, digest, entries.count { it.unread })
                }
            }
            val refs = if (incremental) {
                (oldRefs.values.filterNot { it.bucket in groups } + changed).sortedBy { it.bucket }
            } else {
                changed.sortedBy { it.bucket }
            }
            val updatedRoot = manifest.copy(
                schemaVersion = SHARDED_ROOM_SCHEMA_VERSION,
                entries = emptyList(),
                indexShards = refs,
            )
            val bytes = cipher.encryptArtifact(artifactPath(dir, MANIFEST), json.encodeToString(updatedRoot).toByteArray(Charsets.UTF_8))
            if (!manifestWriter.writeAtomic(File(dir, MANIFEST), bytes)) throw IOException("manifest commit failed")
            updatedRoot
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (!hasPendingManifest(dir)) createdShards.forEach(cleanup::deleteWithSidecars)
            throw cancelled
        } catch (_: Exception) {
            if (!hasPendingManifest(dir)) createdShards.forEach(cleanup::deleteWithSidecars)
            return false
        }

        // From here even cancellation during cleanup must preserve the new snapshot.
        onCommitted()
        val committed = root.copy(entries = manifest.entries)
        val staging = ".staging-" in dir.name
        if (previous != null) committed.inheritPositions(previous)
        if (!staging) cacheManifest(committed)
        RoomStoreDiagnostics.manifestWritten()
        finishCommit {
            if (hadPendingManifest && !staging) cleanup.removeUnreferenced(dir, manifestCache[roomDigest(committed.roomId)] ?: committed)
            val newIds = root.indexShards.mapTo(mutableSetOf()) { it.id }
            oldRefs.values.forEach { old ->
                if (old.id !in newIds) cleanup.deleteWithSidecars(File(dir, "index-${old.id}.enc"))
            }
        }
        return true
    }

    // A recoverable root can reference fresh shards, chunks and attachments even
    // when the final rename failed. Keep its artifacts until the next successful commit.
    private fun hasPendingManifest(dir: File): Boolean = !Files.notExists(manifestWriter.pending(File(dir, MANIFEST)).toPath())

    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private inline fun finishCommit(cleanup: () -> Unit) {
        try {
            cleanup()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            DiagnosticsLog.add("история чата: ошибка уборки после записи (${error.javaClass.simpleName})")
        }
    }

    @Suppress("ThrowsCount")
    private fun readChunk(dir: File, roomId: String, chunkId: String): StoredChunk {
        if (!validChunkId(chunkId)) throw CiphertextCorruptedException("invalid chunk reference")
        val file = File(dir, "chunk-$chunkId.enc")
        RoomStoreDiagnostics.chunkRead()
        val bytes = file.readBytes()
        val plain = cipher.decryptArtifact(artifactPath(dir, file.name), bytes).toString(Charsets.UTF_8)
        val chunk = try {
            json.decodeFromString<StoredChunk>(plain)
        } catch (_: SerializationException) {
            throw CiphertextCorruptedException("invalid chunk payload")
        }
        if (chunk.schemaVersion !in SUPPORTED_ROOM_SCHEMAS) {
            throw UnsupportedRoomHistoryException(chunk.schemaVersion)
        }
        if (chunk.roomId != roomId) {
            throw CiphertextCorruptedException("chunk belongs to another room")
        }
        return chunk
    }

    private fun writeChunk(dir: File, roomId: String, chunkId: String, messages: List<StoredMessage>) {
        if (!validChunkId(chunkId)) throw IOException("invalid generated chunk id")
        ensureDir(dir)
        val chunk = StoredChunk(roomId = roomId, messages = messages)
        val bytes = cipher.encryptArtifact(artifactPath(dir, "chunk-$chunkId.enc"), json.encodeToString(chunk).toByteArray(Charsets.UTF_8))
        if (!AtomicFileWriter().writeAtomic(File(dir, "chunk-$chunkId.enc"), bytes)) {
            throw IOException("chunk write failed")
        }
        RoomStoreDiagnostics.chunkWritten()
    }

    @Suppress("ThrowsCount", "TooGenericExceptionCaught") // Reuse only proven corrupt ciphertext; propagate I/O and key failures.
    private fun storeMessage(
        dir: File,
        message: ChatMessage,
        newlyWrittenAttachments: MutableList<String>,
        verifiedAttachmentSamples: MutableMap<String, String>,
    ): StoredMessage {
        val image = message.imageBase64
        if (image == null) return StoredMessage(message = message.copy(imageBase64 = null), attachmentFile = null)
        val imageBytes = image.toByteArray(Charsets.UTF_8)
        val digest = sha256Hex(imageBytes)
        val name = "att-$digest.enc"
        val target = File(File(dir, ATTACHMENTS), name)
        val existed = target.exists() || File(target.parentFile, target.name + ".tmp").exists()

        val cachedSample = verifiedAttachmentSamples[name]
        if (cachedSample != null) {
            if (cachedSample != image) throw CiphertextCorruptedException("attachment digest collision")
            return StoredMessage(message = message.copy(imageBase64 = null), attachmentFile = name)
        }

        val existingImage = if (target.exists()) {
            try {
                readAttachment(dir, name)
            } catch (failure: Exception) {
                if (!failure.isCorruptCiphertext()) throw failure
                null
            }
        } else {
            null
        }
        if (existingImage != null && existingImage != image) {
            throw CiphertextCorruptedException("attachment digest collision")
        }
        if (existingImage == null) {
            val bytes = cipher.encryptArtifact(artifactPath(dir, "$ATTACHMENTS/$name"), imageBytes)
            if (!AtomicFileWriter().writeAtomic(target, bytes)) throw IOException("attachment write failed")
            RoomStoreDiagnostics.attachmentWritten()
            if (!existed) newlyWrittenAttachments += name
            if (readAttachment(dir, name) != image) throw IOException("attachment write verification failed")
        }
        verifiedAttachmentSamples[name] = image
        return StoredMessage(message = message.copy(imageBase64 = null), attachmentFile = name)
    }

    private fun readAttachment(dir: File, name: String): String {
        if (!ATTACHMENT_FILE.matches(name)) throw CiphertextCorruptedException("invalid attachment reference")
        val file = File(File(dir, ATTACHMENTS), name)
        RoomStoreDiagnostics.attachmentRead()
        val bytes = file.readBytes()
        val plaintext = cipher.decryptArtifact(artifactPath(dir, "$ATTACHMENTS/$name"), bytes)
        if (name != "att-${sha256Hex(plaintext)}.enc") {
            throw CiphertextCorruptedException("attachment digest mismatch")
        }
        return plaintext.toString(Charsets.UTF_8)
    }

    private fun hasQuarantinedManifest(dir: File): Boolean = File(dir, MANIFEST + ".bak").exists()

    private fun resolveLegacySource(roomId: String): File? {
        val perRoom = File(root, "history-${roomDigest(roomId)}.enc")
        if (hasRecoverableCopy(perRoom)) return perRoom
        if (legacyFile.exists() || hasRecoverableCopy(legacyFile)) return legacyFile
        return null
    }

    private fun hasMatchingLegacySource(roomId: String): Boolean {
        val source = resolveLegacySource(roomId) ?: return false
        return try {
            val writer = if (source == legacyFile) legacyWriter else AtomicFileWriter()
            val document = writer.readRecoverable(source) { candidate ->
                if (candidate.length() < EncryptedFileFormat.LEGACY_MIN_BYTES) {
                    throw CiphertextCorruptedException("truncated legacy history")
                }
                candidate.inputStream().use { encrypted ->
                    LegacyHistoryReader(json, cipher.decryptingStream(encrypted)).readHeaderOnly()
                }
            }
            document?.roomId == roomId
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            true // Preserve an unreadable legacy source rather than overwriting it.
        } catch (_: OutOfMemoryError) {
            true
        }
    }

    private fun clearLegacySource(source: File) {
        if (source == legacyFile) {
            legacyWriter.clear(legacyFile)
        } else {
            AtomicFileWriter().clear(source)
        }
    }

    /**
     * After a committed manifest is opened, finish a migration cleanup that a
     * previous process may have interrupted between directory rename and
     * legacy-source removal. Never deletes a source owned by another room.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun clearCommittedLegacySource(roomId: String) {
        val source = resolveLegacySource(roomId) ?: return
        val writer = if (source == legacyFile) legacyWriter else AtomicFileWriter()
        val owner = try {
            writer.readRecoverable(source) { candidate ->
                if (candidate.length() < EncryptedFileFormat.LEGACY_MIN_BYTES) {
                    throw CiphertextCorruptedException("truncated legacy history")
                }
                candidate.inputStream().use { encrypted ->
                    LegacyHistoryReader(json, cipher.decryptingStream(encrypted)).readHeaderOnly()
                }
            }?.roomId
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (owner == roomId) clearLegacySource(source)
    }

    private fun roomDir(roomId: String): File = File(root, "room-${roomDigest(roomId)}")

    /**
     * Убирает staging-каталоги, оставшиеся от прерванных миграций.
     *
     * Приложение работает в одном процессе, поэтому активные миграции этого
     * JVM известны точно; staging из упавшего процесса владельца уже не имеет.
     * Удаляются только каталоги строго вида `room-<sha256>.staging-<uuid>`
     * внутри root: committed-комнаты, legacy-источник и неизвестные каталоги
     * не затрагиваются. Ошибка уборки не прерывает миграцию.
     */
    private fun cleanupOrphanedStagingOnce() {
        if (stagingChecked) return
        val canonicalRoot = runCatching { root.canonicalFile.toPath() }.getOrNull() ?: return
        val children = listFiles(root) ?: return

        fun orphaned(child: File): Boolean {
            if (!STAGING_DIRECTORY.matches(child.name)) return false
            if (child.absolutePath in activeStaging) return false
            val canonical = runCatching { child.canonicalFile.toPath() }.getOrNull() ?: return false
            return canonical.startsWith(canonicalRoot)
        }

        var allDeleted = true
        children.filter(::orphaned).forEach { child ->
            if (!cleanup.deleteRecursively(child)) allDeleted = false
        }
        if (allDeleted) stagingChecked = true
    }

    companion object {
        private const val MAX_RECOVERY_SCAN_PAGE_SIZE = 50
        const val ROOM_SCHEMA_VERSION = 3

        private const val LEGACY_ROOM_SCHEMA_VERSION = 2

        private val SUPPORTED_ROOM_SCHEMAS = setOf(LEGACY_ROOM_SCHEMA_VERSION, SHARDED_ROOM_SCHEMA_VERSION)

        private const val MANIFEST = "manifest.enc"

        private const val INITIAL_ALL_PAGE = 128
        private const val MAX_MESSAGES_PER_CHUNK = 48
        private const val MAX_CHUNK_PAYLOAD_CHARS = 600_000
        private const val MAX_CACHED_ROOMS = 2

        // Только канонический UUID v4, который создаёт UUID.randomUUID():
        // каталог с другим суффиксом не принадлежит приложению и не удаляется.
        private const val STAGING_UUID =
            """[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}"""
        private val ROOM_DIRECTORY = Regex("""room-[0-9a-f]{64}(?:\.staging-$STAGING_UUID)?""")
        private val STAGING_DIRECTORY = Regex("""room-[0-9a-f]{64}\.staging-$STAGING_UUID""")
        private val activeStaging = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        private val ROOM_FILE_ARTIFACT = Regex(
            """(?:history-[0-9a-f]{64}(?:\.pending)?\.enc|history\.enc)(?:\.tmp(?:\.write)?|\.bak)?""",
        )
    }
}

internal class UnsupportedRoomHistoryException(val version: Int) : Exception("unknown room history schema: $version")

@Serializable
internal data class RoomManifest(
    @SerialName("v") val schemaVersion: Int = BoundedRoomStore.ROOM_SCHEMA_VERSION,
    @SerialName("r") val roomId: String,
    @SerialName("n") val nextSequence: Long = 0L,
    @SerialName("e") val entries: List<IndexEntry> = emptyList(),
    @SerialName("x") val indexShards: List<IndexShardRef> = emptyList(),
) {
    // Owned by the synchronized store. Only append operations preserve positions.
    @kotlinx.serialization.Transient
    private var cachedPositions: MutableMap<String, Int>? = null

    val positions: MutableMap<String, Int>
        get() = cachedPositions ?: HashMap<String, Int>(entries.size).also { map ->
            entries.forEachIndexed { index, entry -> map[entry.id] = index }
            cachedPositions = map
        }

    fun inheritPositions(previous: RoomManifest) {
        val map = previous.positions
        for (index in previous.entries.size until entries.size) map[entries[index].id] = index
        cachedPositions = map
        previous.cachedPositions = null
    }
}

@Serializable
internal data class IndexShardRef(
    @SerialName("b") val bucket: Long,
    @SerialName("i") val id: String,
    @SerialName("n") val entryCount: Int,
    @SerialName("h") val sha256: String,
    @SerialName("u") val unreadCount: Int? = null,
)

@Serializable
internal data class StoredIndexShard(
    @SerialName("v") val schemaVersion: Int = BoundedRoomStore.ROOM_SCHEMA_VERSION,
    @SerialName("r") val roomId: String,
    @SerialName("b") val bucket: Long,
    @SerialName("e") val entries: List<IndexEntry> = emptyList(),
)

@Serializable
internal data class IndexEntry(
    @SerialName("i") val id: String,
    @SerialName("s") val seq: Long,
    @SerialName("c") val chunkId: String,
    @SerialName("u") val unread: Boolean = false,
    @SerialName("m") val mine: Boolean = false,
    @SerialName("f") val failed: Boolean = false,
    @SerialName("x") val sending: Boolean = false,
    @SerialName("y") val sent: Boolean = false,
    @SerialName("t") val sentAtMillis: Long = 0L,
    @SerialName("a") val attachmentFile: String? = null,
    @SerialName("p") val pendingImage: Boolean = false,
    @SerialName("r") val read: Boolean = false,
    @SerialName("g") val senderId: String? = null,
    @SerialName("d") val delivered: Boolean = false,
    @SerialName("q") val recipientKey: String? = null,
)

@Serializable
internal data class StoredMessage(
    @SerialName("m") val message: ChatMessage,
    @SerialName("a") val attachmentFile: String? = null,
)

@Serializable
internal data class StoredChunk(
    @SerialName("v") val schemaVersion: Int = BoundedRoomStore.ROOM_SCHEMA_VERSION,
    @SerialName("r") val roomId: String,
    @SerialName("m") val messages: List<StoredMessage> = emptyList(),
)

private const val SHARDED_ROOM_SCHEMA_VERSION = 3
private const val INDEX_ENTRIES_PER_SHARD = 128L
private val SHA256_RE = Regex("[0-9a-f]{64}")
private const val ATTACHMENTS = "attachments"
private val ATTACHMENT_FILE = Regex("""att-[0-9a-f]{64}\.enc""")

private fun hasPageTotals(root: RoomManifest, roomId: String): Boolean {
    if (root.schemaVersion != SHARDED_ROOM_SCHEMA_VERSION || root.roomId != roomId || root.entries.isNotEmpty()) return false
    if (root.indexShards.map { it.bucket }.toSet().size != root.indexShards.size) return false
    return root.indexShards.all {
        !invalidIndexShardReference(it) && it.unreadCount != null && it.unreadCount in 0..it.entryCount
    }
}

private fun invalidIndexShardReference(reference: IndexShardRef): Boolean {
    if (reference.bucket < 0) return true
    if (!validChunkId(reference.id)) return true
    if (reference.entryCount <= 0) return true
    return !SHA256_RE.matches(reference.sha256)
}

private fun isIndexShardConsistent(shard: StoredIndexShard, roomId: String, reference: IndexShardRef): Boolean {
    if (shard.schemaVersion != SHARDED_ROOM_SCHEMA_VERSION) return false
    if (shard.roomId != roomId) return false
    if (shard.bucket != reference.bucket) return false
    if (shard.entries.size != reference.entryCount) return false
    return shard.entries.all { it.seq / INDEX_ENTRIES_PER_SHARD == reference.bucket }
}

private fun encodedEstimate(message: ChatMessage): Int = message.text.length + (message.imageBase64?.length ?: 0) + 256

private fun entryFor(
    message: ChatMessage,
    seq: Long,
    chunkId: String,
    attachmentFile: String?,
): IndexEntry = IndexEntry(
    id = message.id,
    seq = seq,
    chunkId = chunkId,
    unread = !message.isMine &&
        !message.isSystem &&
        (message.isUnreadIncoming || (message.hasIncompleteImage && message.status == MessageStatus.Read)),
    mine = message.isMine,
    failed = message.isMine && message.status == MessageStatus.Failed,
    sending = message.isMine && message.status == MessageStatus.Sending,
    sent = message.isMine && message.status == MessageStatus.Sent,
    delivered = message.isMine && message.status == MessageStatus.Delivered,
    sentAtMillis = message.sentAtMillis,
    attachmentFile = attachmentFile,
    pendingImage = message.hasIncompleteImage,
    read = message.status == MessageStatus.Read,
    senderId = message.senderId,
    recipientKey = message.recipientKey,
)

private fun ensureDir(directory: File) {
    if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
        throw IOException("cannot create ${directory.name}")
    }
}

// A staged room is renamed on commit. Sidecars likewise authenticate as their final target.
private fun artifactPath(dir: File, name: String): String = "${dir.name.substringBefore(".staging-")}/$name"

private fun roomDigest(roomId: String): String = sha256Hex(roomId.toByteArray(Charsets.UTF_8))

private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .toHexString()

private fun newChunkId(): String = UUID.randomUUID().toString().replace("-", "")

private fun validChunkId(id: String): Boolean = id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' }

private fun hasRecoverableCopy(target: File): Boolean = target.exists() ||
    File(target.parentFile, target.name + ".tmp").exists() ||
    File(target.parentFile, target.name + ".tmp.write").exists() ||
    File(target.parentFile, target.name + ".bak").exists()

private fun RoomManifest.shardEntries(bucket: Long): List<IndexEntry> {
    val start = bucket * INDEX_ENTRIES_PER_SHARD
    val offset = entries.binarySearchBy(start) { it.seq }.let { if (it < 0) -it - 1 else it }
    var end = offset
    while (end < entries.size && entries[end].seq / INDEX_ENTRIES_PER_SHARD == bucket) end++
    return entries.subList(offset, end)
}

private val IndexEntry.hasRetryFlag: Boolean get() = failed || sending || sent || delivered

private fun IndexEntry.isRetryCandidate(sinceMillis: Long, recipientKey: String?): Boolean {
    if (!mine) return false
    if (sentAtMillis >= sinceMillis) return true
    return hasRetryFlag && recipientKey != null && this.recipientKey == recipientKey
}

private class RoomArtifactCleanup(private val listFiles: (File) -> Array<File>?) {
    fun removeUnreferenced(dir: File, active: RoomManifest) {
        RoomStoreDiagnostics.fullCleanupScan()
        val keepChunks = active.entries.mapTo(mutableSetOf()) { "chunk-${it.chunkId}.enc" }
        val keepIndexes = active.indexShards.mapTo(mutableSetOf()) { "index-${it.id}.enc" }
        val keepAttachments = active.entries.mapNotNullTo(mutableSetOf()) { it.attachmentFile }
        listFiles(dir).orEmpty().forEach { child ->
            if (!child.isFile) return@forEach
            val base = stripSidecar(child.name)
            if (base.startsWith("chunk-") && base.endsWith(".enc") && base !in keepChunks) {
                deleteWithSidecars(child)
            } else if (base.startsWith("index-") && base.endsWith(".enc") && base !in keepIndexes) {
                deleteWithSidecars(child)
            }
        }
        val attachments = File(dir, ATTACHMENTS)
        listFiles(attachments).orEmpty().forEach { child ->
            val base = stripSidecar(child.name)
            if (base.startsWith("att-") && base.endsWith(".enc") && base !in keepAttachments) {
                deleteWithSidecars(child)
            }
        }
    }

    fun deleteUnreferencedAttachments(dir: File, candidates: Set<String>, entries: List<IndexEntry>) {
        if (candidates.isEmpty()) return
        val referenced = entries.mapNotNullTo(mutableSetOf()) { it.attachmentFile }
        candidates.filterNot { it in referenced }.forEach { name ->
            if (ATTACHMENT_FILE.matches(name)) deleteWithSidecars(File(File(dir, ATTACHMENTS), name))
        }
    }

    fun deleteChunks(dir: File, ids: Collection<String>) {
        ids.distinct().forEach { id ->
            if (validChunkId(id)) deleteWithSidecars(File(dir, "chunk-$id.enc"))
        }
    }

    fun deleteNewAttachments(dir: File, names: Collection<String>, old: Set<String>) {
        names.distinct().forEach { name ->
            if (name !in old && ATTACHMENT_FILE.matches(name)) {
                deleteWithSidecars(File(File(dir, ATTACHMENTS), name))
            }
        }
    }

    fun deleteWithSidecars(target: File) {
        if (target.exists()) RoomStoreDiagnostics.fileDeleted()
        AtomicFileWriter().clear(target)
        deleteRecursively(File(target.parentFile, target.name + ".tmp"))
        deleteRecursively(File(target.parentFile, target.name + ".tmp.write"))
        deleteRecursively(File(target.parentFile, target.name + ".bak"))
    }

    private fun stripSidecar(name: String): String = when {
        name.endsWith(".tmp.write") -> name.removeSuffix(".tmp.write")
        name.endsWith(".tmp") -> name.removeSuffix(".tmp")
        name.endsWith(".bak") -> name.removeSuffix(".bak")
        else -> name
    }

    fun deleteRecursively(target: File): Boolean {
        if (!target.exists()) return true
        // Символическую ссылку удаляем саму, не заходя в её цель за пределы root.
        if (Files.isSymbolicLink(target.toPath())) return target.delete() || !target.exists()
        if (target.isDirectory) {
            // При ошибке перечисления не выдаём успех: delete() ниже
            // подтвердит результат только для действительно пустого каталога.
            val children = listFiles(target)
            if (children != null) {
                for (child in children) {
                    if (!deleteRecursively(child)) return false
                }
            }
        }
        return target.delete() || !target.exists()
    }
}
