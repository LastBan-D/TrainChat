# Google Play Data safety — 2.4.2 preparation evidence

**Status:** implementation evidence for candidate `2.4.2` (`versionCode 38`) on HOLD. This is not a completed Play Console form or a privacy-policy approval. The [2.4.0 draft](data-safety-2.4.0.md) remains historical evidence. Play publication is deferred.

## Current local artifacts and retention paths (inspected from implemented data flows)

| Data | Local path / store | Retention and deletion |
|---|---|---|
| Current chat history, per room | App-private `files/chat-history/room-<sha256(roomId)>/manifest.enc`, encrypted `chunk-<uuid>.enc`, `index-<uuid>.enc`, and `attachments/att-<sha256(photo)>.enc` | Retained until the user clears chat history or clears app storage. `ChatRepository.clear()` deletes all bounded room directories, pending overlays and legacy chat files; a single edit/delete/read removes or rewrites only the affected chunk/index shard and unreferenced attachment. |
| Pending overlay while history is unreadable or remapping | App-private `files/chat-history/history-<sha256(roomId)>.pending.enc` (encrypted, may contain message records, tombstones, mark-all-read flag and the precise read boundary ids) | Retained only until the room history is readable and the merged overlay commits; removed with the room on explicit clear. Legacy overlays without `readIds` are read as room-wide read actions for records they already contain. |
| Legacy chat snapshots before migration | App-private `files/history.enc` (2.3.3/2.4.0 single-file) and `files/chat-history/history-<sha256(roomId)>.enc` (2.4.1 per-room) | Source stays intact on failed/interrupted migration; removed only after staged bounded migration verifies and atomically commits. Explicit clear removes remaining legacy chat artifacts. |
| Atomic-write scratch files | `.tmp`, `.tmp.write`, `.bak` sidecars beside the target under `files/` | Removed on successful commit/rollback or unreferenced cleanup; interrupted staging directories are removed on failure/retry. |
| Recent rooms / last session | App-private encrypted `files/room_history.enc` (Keystore key) | Retained until the user clears recent rooms/history or clears app storage; `RoomHistoryRepository.clearAsync()`. |
| Library records | App-private SharedPreferences `trainchat_library` key `movies_json` (URI, name, duration/size, timestamps, content revision, SHA-256, `accessLost`) | Retained up to 100 entries until removed/evicted; grant ownership follows the entry and persisted SAF read grants are released when a retained entry is removed or evicted. |
| Settings and installation identity | App-private SharedPreferences `trainchat` (playback/notification/power settings, last selected movie URI/name, install device id/token material, host pin per room) | Retained until the user clears app storage. |
| Selected video | Device-local URI; no copy into TrainChat | Persisted SAF read grant belongs to the library entry; revoked/lost access is reflected on the library row and a new picker grant can restore it. |
| Diagnostic log | In-memory bounded log; shared only by explicit system share action | Not uploaded in background; sensitive network labels are masked. |

## Data flows

- Chat text, reactions, edits, deletes, delivery/read state, photos and playback anchors/commands travel directly between the two room peers over local Wi-Fi/emulator network and are encrypted in transit by the room channel. TrainChat operates no message server.
- The manual GitHub Release check contacts `api.github.com` only after an explicit user action (HTTPS GET; no account, install id, chat content or diagnostics sent). The Data safety declaration must account for that request's ordinary network metadata.
- No advertising, analytics, crash-reporting or telemetry SDK is added by the 2.4.2 changes; re-check the final dependency graph before filing.

## Unchanged draft limits

This file records observed paths for the candidate and does not mark Play Console checkboxes. Physical device/OEM storage behavior, Play definitions and privacy-policy approval remain outside this local run.
