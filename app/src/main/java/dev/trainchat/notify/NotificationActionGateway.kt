package dev.trainchat.notify

/** Узкий порт для действий уведомлений; receivers не знают про composition root. */
object NotificationActionGateway {
    @Volatile
    private var replyHandler: ((String, String, String?, String, (Boolean) -> Unit) -> Unit)? = null

    @Volatile
    private var disconnectHandler: ((String?) -> Unit)? = null

    fun register(
        reply: (String, String, String?, String, (Boolean) -> Unit) -> Unit,
        disconnect: (String?) -> Unit,
    ) {
        replyHandler = reply
        disconnectHandler = disconnect
    }

    fun sendReply(
        roomId: String,
        processToken: String,
        sessionInstanceId: String?,
        text: String,
        onResult: (Boolean) -> Unit,
    ) {
        val handler = replyHandler
        if (handler == null) onResult(false) else handler(roomId, processToken, sessionInstanceId, text, onResult)
    }

    fun disconnect(sessionId: String? = null) {
        disconnectHandler?.invoke(sessionId)
    }
}

/** Pure validation of notification reply context before dispatching a reply. */
internal object NotificationReplyContext {
    fun isCurrentProcess(expected: String?, current: String): Boolean = !expected.isNullOrBlank() && expected == current
}
