# Stage 0: completion of remaining tasks - 12/14/2026
Continuation of [stage 0 audit](2026-12-14-stage0-audit.md). All changes are made by
in the working tree of the `plan/2.4-acceptance` branch on top of `49e9580`. Publication
2.4.0 was not carried out.
## What has been done
### R0-03. Media-FGS and player notification
- Added `service/PlaybackService` (`MediaSessionService`,
`foregroundServiceType="mediaPlayback"`, `exported=false`) with
`DefaultMediaNotificationProvider`, channel `playback`
(`IMPORTANCE_LOW`, `VISIBILITY_PRIVATE`) and the Stop button.
- `PlaybackNotification` has been removed from the composition `PlayerScreen`: notification and
foreground mode no longer disappear when switching to chat/settings.
- `PlaybackController.mediaSession` creates `MediaSession` with `sessionActivity`
on `MainActivity`, play/pause/stop buttons and generation counter after
`release()`. `PlaybackController.release()` releases `MediaSession` and
`ExoPlayer` (recall safe), `PlaybackService.onDestroy`
calls it, Stop in the notification stops the service.
- Audio focus and `AUDIO_BECOMING_NOISY` are stored in `PlaybackController.get`.
- `ChatSyncService` no longer declares the extra type `mediaPlayback`.
### R0-04. Global “background pause”
- Added `di/BackgroundPauseController` to `ProcessLifecycleOwner`:
`ON_STOP` → pause when the setting is enabled and the player is present,
`ON_START` → reset `backgroundPaused`; the decision was made into a pure function `decideBackgroundPause`.
- Observer was removed from `PlayerScreen` (previously it was tied to
`NavBackStackEntry` and paused when going to chat).
- `AppGraph.setAppVisible` is no longer resets `backgroundPaused` by
`onPause` Activity.
- Explicit play from the curtain/lockscreen in the background removes the background pause for the guest.
- Added dependency `androidx.lifecycle:lifecycle-process`; lock file and
verification-metadata updated with regular Gradle tasks.
### R0-05. Process death and session recovery

- `LastSession` received field `stage` (`hosting`/`connected`, default
`connected`) with JSON backwards compatibility; `RoomHistoryRepository`
publishes `loaded`.
- `MainActivity` consumes `EXTRA_OPEN_CHAT` once (`removeExtra`) and
calls `setIntent` in `onNewIntent`.
- `AppGraph`: one-time `consumeOpenChat`, delayed opening of chat
`pendingOpenChat`, `isChatSessionReady()` (room + loaded history),
`hasSavedSession()` via `isSavedSessionUsable`.
- `SessionRestorePolicy` and `AppNavHost`: protected routes `chat/watch/join/
create` after kill without a saved session go to Home; when a saved
session is restored, the notification does not open an empty chat,
is waiting for the history to load; unsuccessful recovery removes dead
Chat/Player.
- `rememberSaveable`: draft, reply/edit id, photoRoom in
`ChatScreen`; draft in `ChatDock`; `chatState`, `controlsVisible`,
`fullscreen` to `PlayerScreen`; fields Join and `lastPayload` (encode string);
search/view in `LibraryScreen`.
### R0-06. Integrity of chat and control messages
- **Photo:** `ChatMessage.senderKey`; `ImageChunkAssembler` stores
`(senderId, senderKey)`, does not overwrite pending with another author/key,
rejects a chunk with a foreign/empty author or key; `ChatInbox` rejects
re-heading an existing message with another `senderId`/`senderKey`
and checks the author/key before `replaceImage`.
- **Ack:** `ChatAck` received `senderId/senderKey/to/signature`; signature
`MessageSigner.ackPayload`; auto-ack and `markRead` are signed; host
checks and relays only signed ack; the guest checks the signature
and the key PIN; `ChatInbox.onAck` only accepts `to == localId` from
of a non-empty `senderId` and does not downgrade `Read`.
- **Ready/Media:** `ReadyState` on the host changes only its session record;
guest `MediaUpdate` is not relayed to others as host media;
unknown guest messages do not fall into the general stream.
- **Playback:** `PlaybackCommand` is signed (`senderId/senderKey/
signature`), the host accepts only the signed command from the session and does not
  relay it; `positionMs` commands and anchors are limited to `0…7 days`,
`targetFor` is overflow protected, `SyncCoordinator` clamps seek and
publish.
- **Hello/replay:** `SecureChannel` calculates SHA-256 channel binding from
ephemeral keys; `MessageSession` includes binding in proof `Hello`,
checks it and rejects repeated `Hello` after Ready.
- **Host key pinning:** QR v5 contains the host signature key
(`PairingPayload.hostSigningKey`), the guest strictly checks it with key
`Hello`; for legacy QR without a key, the TOFU pin in `SettingsStore` by
roomId is valid. QR v4/v3 continue to be read.
- `SECURITY.md` and `CHANGELOG.md` updated.
### R0-07. CI and release artifact
- All actions in `ci.yml`, `codeql.yml`, `dependency-review.yml` are assigned with
full SHA with a version comment; `actions/dependency-review-action@v5`
replaced with the existing v5.0.1 tag (the previous `@v5` did not exist).
- Explicit verification of JDK 21 (`java -version`) has been added to CI.
- Release APK verification has been moved to `.github/scripts/verify-release-apk.sh`
(signed v3, CN, SHA-256 certificate, versionCode/versionName, minSdk 31,
debuggable=false, allowBackup=false, 16 permissions without WAKE_LOCK, size and
SHA-256 APK); CI step calls script, `RELEASE.md` updated.
- Script tested locally on `dist/TrainChat-2.4.0-release.apk`.
## New/updated tests
- `BackgroundPausePolicyTest`, `PlaybackControllerTest`,
`SessionRestorePolicyTest` (including JSON compatibility `LastSession`).
- `NotificationChannelsTest`: channel `playback` (`LOW`, `PRIVATE`).
- `ManifestContractTest`: `PlaybackService` is not exported and has the type
`mediaPlayback`.
- `PairingPayloadTest`: v5 with host key, invalid key, reading v4.
- `SecureChannelTest`: channel binding matches between the parties and unique to the
handshake.
- `MessageSessionTest`: proof binding to the transcript, repeated Hello,
match/mismatch of the assigned host key.
- `ChatRepositoryTest`: someone else's title/key does not intercept the pending photo,
ack to the wrong recipient is ignored, `Read` does not goes down.
- `SyncEngineTest`: anchors/commands with `positionMs` out of range are ignored.
- `SwitchableTransportTest`: host only accepts signed
`PlaybackCommand`/`ChatAck` from a verified participant, commands not
rebroadcast to other guests.
## Status
Stage 0 closed on 12/14/2026 by commit `f9e032d5d9fb11f89e6fd620ee3b28b9fd94f743`.
Tasks and conditions that required action were removed from `PLAN.md` person:
R0-08 (physical devices), offline copies/key recovery, separate
owner matrix confirmation, owner consent by threat model,
GitHub-only/Play solution and two-phone checks. Next according to the plan -
stage 1 “Stabilization”; publishing 2.4.0 still requires passing
stages 1–3 and the release gate.
