package dev.trainchat.notify

/** Узкий порт для действий уведомлений; receivers не знают про composition root. */
object NotificationActionGateway {
    @Volatile
    private var replyHandler: ((String, String, String, (Boolean) -> Unit) -> Unit)? = null

    @Volatile
    private var disconnectHandler: (() -> Unit)? = null

    fun register(
        reply: (String, String, String, (Boolean) -> Unit) -> Unit,
        disconnect: () -> Unit,
    ) {
        replyHandler = reply
        disconnectHandler = disconnect
    }

    fun sendReply(roomId: String, processToken: String, text: String, onResult: (Boolean) -> Unit) {
        val handler = replyHandler
        if (handler == null) onResult(false) else handler(roomId, processToken, text, onResult)
    }

    fun disconnect() {
        disconnectHandler?.invoke()
    }
}

/** Pure validation of notification reply context before dispatching a reply. */
internal object NotificationReplyContext {
    fun isCurrentProcess(expected: String?, current: String): Boolean = !expected.isNullOrBlank() && expected == current

    fun matchesRoom(expected: String?, active: String?): Boolean = !expected.isNullOrBlank() && expected == active
}
