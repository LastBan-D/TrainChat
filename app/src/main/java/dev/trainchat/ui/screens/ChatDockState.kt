package dev.trainchat.ui.screens

internal enum class ChatDockState {
    Hidden,
    Peek,
    Half,
    Full,
    ;

    fun step(expand: Boolean): ChatDockState {
        val offset = if (expand) 1 else -1
        return entries[(ordinal + offset).coerceIn(0, entries.lastIndex)]
    }
}
