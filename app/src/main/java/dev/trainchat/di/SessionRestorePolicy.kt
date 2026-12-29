package dev.trainchat.di

import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.LastSession

const val SAVED_SESSION_TTL_MS = 24 * 60 * 60 * 1000L

/** Защищённые маршруты, которые не имеют смысла без активной комнаты. */
fun isSessionProtectedRoute(route: String?): Boolean = route in setOf("chat", "watch", "join", "create")

fun isSavedSessionUsable(
    saved: LastSession?,
    now: Long,
    ttlMs: Long = SAVED_SESSION_TTL_MS,
): Boolean {
    if (saved == null || saved.savedAt <= 0L) return false
    val age = now - saved.savedAt
    if (age < 0L || age >= ttlMs) return false
    return runCatching { PairingPayload.decode(saved.payload) }.isSuccess
}

enum class InitialRouteAction { WAIT, STAY, RESTORE_SESSION, GO_HOME }

/**
 * Решение при старте/восстановлении процесса:
 * - ждём асинхронное чтение истории комнат;
 * - на защищённом маршруте без сессии восстанавливаем сохранённую комнату,
 *   а если её нет — уходим на Home, не оставляя пустой Chat/Player.
 */
fun decideInitialRoute(
    historyLoaded: Boolean,
    currentRoute: String?,
    status: ConnectionStatus,
    hasSavedSession: Boolean,
): InitialRouteAction {
    if (!historyLoaded || currentRoute == null) return InitialRouteAction.WAIT
    if (!isSessionProtectedRoute(currentRoute)) return InitialRouteAction.STAY
    if (status != ConnectionStatus.Idle) return InitialRouteAction.STAY
    return if (hasSavedSession) InitialRouteAction.RESTORE_SESSION else InitialRouteAction.GO_HOME
}

enum class OpenChatAction { WAIT_FOR_ROUTE, OPEN_CHAT, RESTORE_AND_OPEN, GO_HOME }

/** Одноразовая обработка перехода в чат из уведомления. */
fun decideOpenChat(
    routeKnown: Boolean,
    chatReady: Boolean,
    hasSavedSession: Boolean,
    status: ConnectionStatus,
): OpenChatAction = when {
    !routeKnown -> OpenChatAction.WAIT_FOR_ROUTE
    chatReady -> OpenChatAction.OPEN_CHAT
    hasSavedSession && status == ConnectionStatus.Idle -> OpenChatAction.RESTORE_AND_OPEN
    status == ConnectionStatus.Connected ||
        status == ConnectionStatus.Reconnecting ||
        status == ConnectionStatus.Searching ||
        status == ConnectionStatus.Connecting ||
        status == ConnectionStatus.Handshaking ||
        status == ConnectionStatus.WaitingApproval -> OpenChatAction.WAIT_FOR_ROUTE
    else -> OpenChatAction.GO_HOME
}
