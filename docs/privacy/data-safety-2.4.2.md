# Google Play Data safety — 2.4.2 preparation evidence

Historical preparation for a possible Play data safety declaration. TrainChat 2.4.2 (38) is distributed through GitHub Releases.

## Current local artifacts and retention paths (inspected from implemented data flows)

| Data | Local path / store | Retention and deletion |
|---|---|---|
| Current chat history, per room | App-private `files/chat-history/room-<sha256(roomId)>/manifest.enc`, encrypted `chunk-<uuid>.enc`, `index-<uuid>.enc`, and `attachments/att-<sha256(photo)>.enc` | Retained until the user clears chat history or clears app storage. `ChatRepository.clear()` deletes all bounded room directories, pending overlays and legacy chat files; a single edit/delete/read removes or rewrites only the affected chunk/index shard and unreferenced attachment. |
| Pending overlay while history is unreadable or remapping | App-private `files/chat-history/history-<sha256(roomId)>.pending.enc` (encrypted, may contain message records, tombstones, mark-all-read flag and the precise read boundary ids) | Retained only until the room history is readable and the merged overlay commits; removed with the room on explicit clear. Legacy overlays without `readIds` are read as room-wide read actions for records they already contain. |
| Legacy chat snapshots before migration | App-private `files/history.enc` (2.3.3 single-file) and `files/chat-history/history-<sha256(roomId)>.enc` (2.4.0/2.4.1 per-room) | Source stays intact on failed/interrupted migration; removed only after staged bounded migration verifies and atomically commits. Explicit clear removes remaining legacy chat artifacts. |
| Atomic-write scratch files | `.tmp`, `.tmp.write`, `.bak` sidecars beside the target under `files/` | Removed on successful commit/rollback or unreferenced cleanup; interrupted staging directories owned by the app (canonical v4 UUID names) are removed on failure/retry, while unknown directories are preserved. |
| Recent rooms / last session | App-private encrypted `files/room_history.enc` (Keystore key) | Retained until the user clears recent rooms/history or clears app storage; `RoomHistoryRepository.clearAsync()`. |
| Library records | App-private SharedPreferences `trainchat_library` key `movies_json` (URI, name, duration/size, timestamps, content revision, SHA-256, `accessLost`) | Retained up to 100 entries until removed/evicted; persisted document grants are released after both the library and the active selection let them go. |
| Settings and installation identity | App-private SharedPreferences `trainchat` (playback/notification/power settings, last selected movie URI/name, install device id/token material, host pin per room) | Retained until the user clears app storage. |
| Solo playback resume positions | App-private SharedPreferences `trainchat` keys `resume_<sha256(uri)>` (hex SHA-256 of the selected movie URI) or `resume_<sha256(uri + newline + contentRevision)>` when the library knows the content revision; value is a long resume position in milliseconds | Retained until overwritten by a newer saved position for that URI/revision or until the user clears app storage/uninstalls. `SettingsStore.setResumePosition` overwrites the value and removes the legacy `resume_<uri.hashCode()>` key when it reads or writes; clearing chat history/recent rooms does not remove these preferences. |
| In-memory bitmap caches | Process memory only: LRU caches for decoded chat photos and library thumbnails (up to 4 MiB each) | Not persisted; evicted least-recently-used and dropped when the process ends. |
| Selected video | Device-local URI; no copy into TrainChat | The selection retains its persisted SAF grant while the player uses it. A new picker grant can restore lost access. |
| Diagnostic log | In-memory bounded log; shared only by explicit system share action | Not uploaded in background; sensitive network labels are masked. |

## Data flows

- Chat text, reactions, edits, deletes, delivery/read state, photos and playback anchors/commands travel directly between the two room peers over local Wi-Fi/emulator network and are encrypted in transit by the room channel. TrainChat operates no message server. Delivery and read receipts advance the stored message status (Sent → Delivered → Read); the status remains with the encrypted message until it is deleted or history is cleared.
- The manual GitHub Release check contacts `api.github.com` only after an explicit user action (HTTPS GET; no account, install id, chat content or diagnostics sent). The Data safety declaration must account for that request's ordinary network metadata.
- No advertising, analytics, crash-reporting or telemetry SDK is added by the 2.4.2 changes; re-check the final dependency graph before filing.

## Unchanged draft limits

This file records observed paths for the candidate and does not mark Play Console checkboxes. Physical device/OEM storage behavior, Play definitions and privacy-policy approval remain outside this local run.
