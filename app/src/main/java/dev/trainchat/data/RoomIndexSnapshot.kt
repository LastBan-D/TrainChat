package dev.trainchat.data

/**
 * Copy-on-write index for an upsert transaction. The store serializes transactions
 * and stops editing the snapshot as soon as the manifest is published. A failed
 * commit can drop this snapshot without changing any blocks of the cached index.
 */
internal class RoomIndexSnapshot(source: List<IndexEntry>) :
    AbstractList<IndexEntry>(),
    RandomAccess {
    private val blocks: MutableList<MutableList<IndexEntry>> = if (source is RoomIndexSnapshot) {
        source.blocks.toMutableList()
    } else {
        source.chunked(BLOCK_SIZE).mapTo(mutableListOf()) { it.toMutableList() }
    }
    private val owned = mutableSetOf<Int>()
    override var size: Int = source.size
        private set

    override fun get(index: Int): IndexEntry = blocks[index / BLOCK_SIZE][index % BLOCK_SIZE]

    private fun writable(block: Int): MutableList<IndexEntry> {
        if (owned.add(block)) {
            if (block == blocks.size) {
                blocks.add(ArrayList(BLOCK_SIZE))
            } else {
                blocks[block] = blocks[block].toMutableList()
            }
        }
        return blocks[block]
    }

    operator fun set(index: Int, entry: IndexEntry) {
        require(index in indices)
        writable(index / BLOCK_SIZE)[index % BLOCK_SIZE] = entry
    }

    fun append(entry: IndexEntry) {
        writable(size / BLOCK_SIZE).add(entry)
        size++
    }

    private companion object {
        const val BLOCK_SIZE = 128
    }
}
