# TrainChat security

## Reporting vulnerabilities

The repository is public. For a private report, use **Security → Report a vulnerability** if the option is available, or contact the owner through the contact details on their profile. Availability of the private form depends on repository settings. [LastBan-D](https://github.com/LastBan-D)

Do not publish details before discussing the issue and releasing a fix.

Include in the report:

- app version (`versionName` in Settings);
- device and Android version;
- reproduction steps and expected/actual behavior;
- if possible, logs (`adb logcat`) and scenario (one phone, hotspot, or shared network).

## What counts as a vulnerability

- reading another person's messages, room history, or files without the room key;
- bypassing encryption (PSK + ECDH, AES-GCM) or participant authentication;
- impersonating the author of a message/edit/deletion/reaction without the installation signing key (protocol v4);
- joining a room without host approval;
- remote code execution or access to app data outside its sandbox;
- disclosing the history key from Keystore or the PSK without the user's knowledge;
- bypassing `FLAG_SECURE` or the sensitive clipboard on the QR screen.

## Trust model

- In protocol v4, authorship of messages, edits, deletions, reactions, and photo chunks is confirmed with the installation key (EC P-256). On approval, the host binds the installation token, `deviceId`, and key. The host keeps approval and binding in memory until the room ends or is recreated. A guest's binding to the first valid sender key is kept in the current transport session and reset when that session ends.
- Before authentication, the host limits occupied slots to at most 4 connections total and 2 from one IP. The first frame has a 2 s timeout; the normal timeout applies after the handshake. This limits rapid reconnects and slow pre-auth slot holding.
- The host is the room's trust point: it approves installations and relays messages. A compromised host is outside this model.
- Protocol v4 is required. A 2.3.3 peer (v3) cannot connect, so downgrade does not disable signature checks.
- QR v5 contains the host's public signing key. The guest checks that the key from `Hello` matches the QR key (stage 0, R0-06). For older QR codes without a key, TOFU pins the host key to the room. The `Hello` signature is bound to the handshake transcript (`SecureChannel` channel binding), so a recorded `Hello` from another session or a repeated `Hello` after Ready is rejected.
- `ChatAck`, `PlaybackCommand`, `MediaUpdate`, and `ReadyState` are attributed: acknowledgements and playback commands are signed with the installation key and checked against the session key; a read receipt is accepted only from its `to` recipient and cannot downgrade `Read`; guest `MediaUpdate` messages are not relayed as host media; command and anchor `positionMs` values are limited to 0…7 days.
- A photo is bound to its author and header key. A message with an existing ID cannot be restarted by a different `senderId`/`senderKey`; pending assembly and chunks from another author/key are rejected.

## Response times

- Acknowledge receipt within **7 days**.
- Assess the issue and agree on a remediation plan, usually within the following 7–14 days.
- Critical vulnerabilities (access to another person's data without the key) are prioritized for the next patch release.

## What is not a vulnerability

- **Denial of service and other availability problems on the local network when the room PSK is shared.** Every room participant knows its key. This is a known model limitation (a participant with the PSK already has access to the channel). The pre-auth limiter only slows slot exhaustion; it does not protect public Wi-Fi from DoS.
- Device loss or compromise of the user's screen/system: the app cannot protect against the phone's owner.
- Denial of service caused by battery depletion or overheating; this does not apply to the network layer.
- Social engineering and physical access to a device.
