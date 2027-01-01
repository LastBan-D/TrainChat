# TrainChat security

## Reporting vulnerabilities

The BLE branch is experimental. There is no scheduled response or patch timeline. Contact the [repository owner](https://github.com/LastBan-D) privately if they list a contact method. Keep sensitive details out of public issues.

Include in the report:

- app version (`versionName` in Settings);
- device and Android version;
- reproduction steps and expected/actual behavior;
- the failing BLE stage, host and guest roles, emulator or hardware, and a short redacted log excerpt. Omit room codes, QR images, keys, Bluetooth addresses, raw UI dumps and personal media.

## What counts as a vulnerability

- reading another person's messages, room history, or files without the room key;
- bypassing encryption (PSK + ECDH, AES-GCM) or participant authentication;
- impersonating the author of a message/edit/deletion/reaction without the installation signing key (protocol v4);
- joining a room without host approval;
- remote code execution or access to app data outside its sandbox;
- disclosing the history key from Keystore or the PSK without the user's knowledge;
- bypassing `FLAG_SECURE` or the sensitive clipboard on the QR screen.

## Bluetooth discovery

The advertised UUID contains a stable room-derived selector and a dynamically assigned channel number. A nearby observer can correlate repeated announcements for the same room. Treat the selector as public and the QR or manual room code as secret. System pairing and application authentication serve different purposes. Confirm the intended peer before approving a guest.

## Trust model

The protocol compatibility notes below describe message formats. A shared protocol version alone does not provide transport compatibility with a Wi-Fi installation.

- In protocol v4, authorship of messages, edits, deletions, reactions, and photo chunks is confirmed with the installation key (EC P-256). On approval, the host binds the installation token, `deviceId`, and key. The host keeps approval and binding in memory until the room ends or is recreated. A guest's binding to the first valid sender key is kept in the current transport session and reset when that session ends.
- Before authentication, the host limits occupied slots to at most 4 connections total and 2 per observed peer address. The BLE link starts with a 10 s read watchdog. Bluetooth addresses may change and are unsuitable as persistent identities. This limits rapid reconnects and slow pre-auth slot holding.
- The host is the room's trust point: it approves installations and relays messages. A compromised host is outside this model.
- Protocol v4 is required. A 2.3.3 peer (v3) cannot connect, so downgrade does not disable signature checks.
- Protocol v4 compatibility with 2.4.0/2.4.1: 2.4.2 sends two proofs in `Hello` — the legacy `keyProof` signed in the 32-bit `RoomId.ofPsk` domain (verified by 2.4.1) and `keyProofV2` signed in the 256-bit domain over `helloPayloadV2` including media metadata. When `keyProofV2` is present it is mandatory: an invalid `keyProofV2` is rejected and never falls back to the legacy proof. The signing domain is fixed for the session: 2.4.2↔2.4.2 uses the 256-bit domain, while peers at 2.4.0/2.4.1 use the legacy 32-bit domain and the transport re-signs outgoing local frames in the peer's domain.
- QR v5 contains the host's public signing key. The guest checks that the key from `Hello` matches the QR key (stage 0, R0-06). For older QR codes without a key, TOFU pins the host key to the room. The `Hello` signature is bound to the handshake transcript (`SecureChannel` channel binding), so a recorded `Hello` from another session or a repeated `Hello` after Ready is rejected.
- `ChatAck`, `PlaybackCommand`, `MediaUpdate`, and `ReadyState` are attributed: acknowledgements, playback commands and `MediaUpdate` are signed with the installation key and checked against the session key. `MessageSession` does not apply `MediaUpdate` or `Welcome` to `_peer.media`: a host `Welcome` is ignored, every `MediaUpdate` reaches the transport where its signature is verified, and only then are the roster and `session.peer` media updated. Host-side unsigned `MediaUpdate` frames are dropped, and the media carried in a legacy `Hello` without `keyProofV2` is not trusted (`null` until an authenticated host `Welcome` or a signed `MediaUpdate`). The host media observed by a guest comes only from the authenticated `Welcome` or a signed `MediaUpdate`. The single compatibility exception is a peer fixed as legacy (2.4.0/2.4.1, `Hello` without `keyProofV2`): host and guest accept an unsigned `MediaUpdate` from that older peer as an advisory frame attributed to the authenticated session, because those versions did not sign `MediaUpdate`. A read receipt is accepted only from its `to` recipient and cannot downgrade `Read`; guest `MediaUpdate` messages are not relayed as host media; command and anchor `positionMs` values are limited to 0…7 days.
- Media identity claims are advisory UI and synchronization guards, not proof that a peer possesses the media. A signature authenticates which paired peer sent `MediaUpdate`, not that the claimed file exists on that device: an approved paired peer can still claim metadata matching the host's media (including a SHA-256 learned from `Welcome`) to pass the media-match check and send playback commands. Matching catches accidental mismatches; room approval and signed playback commands remain the security boundary for who may control playback.
- A photo is bound to its author and header key. A message with an existing ID cannot be restarted by a different `senderId`/`senderKey`; pending assembly and chunks from another author/key are rejected.

## What is not a vulnerability

- **Denial of service and other availability problems over the local radio link when the room PSK is shared.** Every room participant knows its key. This is a known model limitation (a participant with the PSK already has access to the channel). The pre-auth limiter only slows slot exhaustion; it does not protect public Wi-Fi from DoS.
- Device loss or compromise of the user's screen/system: the app cannot protect against the phone's owner.
- Denial of service caused by battery depletion or overheating; this does not apply to the network layer.
- Social engineering and physical access to a device.
