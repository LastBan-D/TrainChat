# BLE branch privacy review

Scope: experimental Android builds from `feature/ble-only`. This is a technical inventory for reviewers. Keep earlier Data Safety records attached to their original versions.

| Surface | Data and handling | What to verify |
|---|---|---|
| Discovery | A nearby scanner can observe the service UUID, including a room-derived selector and dynamic PSM. Reusing the same room can link announcements. | No raw room code, user-selected display name or photo in the advertising payload. Stop advertising on room close. |
| Joining | QR and manual codes carry a room secret. The host approves the guest separately from any Android Bluetooth pairing prompt. | Check denial, retry, wrong room, and manual entry with camera access denied. Keep room codes out of screenshots and logs. |
| Session | The app exchanges playback state, media identity information, text, photo chunks, reactions and acknowledgements over the protected session. Each peer reads its local movie. | Verify delivery with mobile data and Wi-Fi off. Use synthetic media and remove user identifiers from reports. |
| Storage | Room history and photo attachments are stored locally with encryption. Debug and production package storage are separate. | Reopen and restart on the same installation. Verify legacy history with a matching signature and package before claiming migration. |
| Notifications | Message previews and quick replies can expose content to anyone with access to the device or notification surface. | Check lock-screen settings, notification denial and stale replies with synthetic text. |
| Updates | A user-initiated version check contacts GitHub. Internet access is independent of the nearby room. | Exercise this separately from offline playback. |

## Permission review

The [source manifest](../../app/src/main/AndroidManifest.xml) requests `BLUETOOTH_SCAN` with `neverForLocation`, `BLUETOOTH_CONNECT` and `BLUETOOTH_ADVERTISE`. The current app checks all three for both roles. Camera access supports QR scanning. Media and notification access depend on Android version and user consent.

Review the merged APK with [verify-release-apk.sh](../../.github/scripts/verify-release-apk.sh). The BLE baseline includes `ACCESS_NETWORK_STATE`, `INTERNET` and `WAKE_LOCK`. The presence of these permissions alone cannot establish which transport carried a message. Check the [connection lifecycle](../ble-architecture.md) and collect redacted evidence from both peers.
