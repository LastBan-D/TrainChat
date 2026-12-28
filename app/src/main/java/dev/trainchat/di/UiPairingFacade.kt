package dev.trainchat.di

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.data.RoomHistoryEntry
import dev.trainchat.net.WifiPermissions

/** UI-facing aliases and parsing helpers for pairing codes and Wi-Fi permissions. */
typealias UiPairingPayload = PairingPayload
typealias UiWifiPermissions = WifiPermissions
typealias UiRoomId = RoomId

fun decodePairingCode(text: String): UiPairingPayload = PairingPayload.decode(text)

fun isValidManualHost(ip: String): Boolean = PairingPayload.isValidManualHost(ip)

fun roomKeyOf(entry: RoomHistoryEntry): String = RoomId.of(entry.toPayload())
