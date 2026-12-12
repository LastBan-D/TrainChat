package dev.trainchat.ui.screens

/**
 * Чистые решения для автопрокрутки чата: их легко проверить юнит-тестом,
 * не поднимая Compose.
 */
internal object ChatAutoscrollPolicy {

    /** Нужно ли ехать к последнему сообщению. */
    fun shouldScroll(messageCount: Int, followBottom: Boolean): Boolean =
        messageCount > 0 && followBottom

    /**
     * После жеста пользователя следуем за новыми сообщениями, только если
     * список уже прижат к низу. Наверх отлистали — больше не навязываемся.
     */
    fun followBottomAfterDrag(canScrollForward: Boolean): Boolean = !canScrollForward
}
