package dev.trainchat.ui.screens

import dev.trainchat.crypto.RoomId
import dev.trainchat.data.RoomHistoryEntry

/**
 * Строка «Недавних комнат». Раньше список группировался по собеседнику и
 * показывал только последнюю комнату с ним: вернуться в предыдущую было
 * нельзя. Теперь одна строка = одна комната (уникальный PSK), а короткий
 * `roomKey` позволяет различить комнаты с одинаковым именем.
 */
internal data class RecentRoomRow(
    val entry: RoomHistoryEntry,
    val roomKey: String?,
    val title: String = entry.peerName ?: entry.displayName,
)

internal fun buildRecentRoomRows(entries: List<RoomHistoryEntry>): List<RecentRoomRow> {
    val seen = mutableSetOf<String>()
    return entries
        .sortedByDescending { it.lastConnectedAt }
        .mapNotNull { entry ->
            val roomKey = runCatching { RoomId.of(entry.toPayload()) }.getOrNull()
            // Одна комната могла быть записана и как гостевая, и как хостовая
            // (один PSK) — показываем её один раз, самую свежую запись.
            val identity = roomKey?.let { "room:$it" } ?: "entry:${entry.id}"
            if (!seen.add(identity)) null else RecentRoomRow(entry, roomKey)
        }
}
