package dev.trainchat.di

import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.RoomId
import dev.trainchat.data.RoomHistoryEntry
import dev.trainchat.net.BlePermissions

/** UI-facing aliases and parsing helpers for pairing codes and Bluetooth permissions. */
typealias UiPairingPayload = PairingPayload
typealias UiWifiPermissions = BlePermissions
typealias UiRoomId = RoomId

fun decodePairingCode(text: String): UiPairingPayload = PairingPayload.decode(text)


fun roomKeyOf(entry: RoomHistoryEntry): String = RoomId.of(entry.toPayload())
