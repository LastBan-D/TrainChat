package dev.trainchat.chat

/** Потокобезопасное множество с вытеснением самого старого идентификатора. */
internal class BoundedDedupSet(private val limit: Int) {
    private val items = LinkedHashSet<String>()

    /** @return true, если элемент новый; повтор уже имеющегося — false. */
    @Synchronized
    fun add(value: String): Boolean {
        if (!items.add(value)) return false
        if (items.size > limit) items.remove(items.first())
        return true
    }

    @Synchronized
    fun addAll(values: Collection<String>): Boolean {
        var added = false
        for (value in values) added = add(value) || added
        return added
    }

    @Synchronized
    fun remove(value: String): Boolean = items.remove(value)

    @Synchronized
    operator fun contains(value: String): Boolean = items.contains(value)

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun clear() {
        items.clear()
    }
}
