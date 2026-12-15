# Google Play Data safety — 2.4.0 preparation draft

**Status:** implementation evidence and draft only. This is not a completed
Play Console form or a privacy-policy approval. Google Play publication remains
out of scope until the owner decides to submit the AAB.

Google's current Data safety instructions define collection to include user
data sent off-device by the app or its SDKs. Review the [official form
requirements](https://support.google.com/googleplay/android-developer/answer/10787469)
again before submission, and include all SDK behavior in the final declaration.

## Observed 2.4.0 data flows

| Data | Where it goes | Protection and user control |
|---|---|---|
| Chat text, reactions, edits, deletes, delivery state, and attached photos | Directly between devices in the room selected by the users over local Wi-Fi; no TrainChat-operated message server | Encrypted in transit by the room channel; local chat history is encrypted with an Android Keystore key and can be cleared in Settings |
| Room pairing payload (room key, optional hotspot credentials, host address) | Directly to the joining peer through QR/manual entry and local network connection | Sensitive pairing data; retained room/session history is encrypted locally and can be cleared by the user |
| Message history and recent room/session data | App-private storage on the same device | Encrypted at rest; each chat room has a separate file; delete through the history controls or clear app storage |
| Selected video URI and playback metadata | App-private local state; the video itself stays on each device | User chooses the local video; access can be revoked in Android settings |
| Version-check request | `api.github.com`, only after the user taps **Check GitHub Releases** | HTTPS GET with no TrainChat account, installation identifier, chat data, or diagnostics in the request; GitHub receives ordinary network request metadata such as the source IP |
| Diagnostic log | Memory on the device; shared only if the user taps the system share action and selects a destination | No background upload; sensitive network labels/addresses are masked before display/export |

## Draft declaration notes

- No account, advertising, analytics, crash-reporting, or telemetry SDK was
  found in the app module dependency inventory reviewed for this draft. Recheck
  the final release dependency graph before filing.
- The app does not send chat content, room keys, photos, or diagnostics to a
  developer-operated server. Peer-to-peer room traffic is initiated by the
  user and addressed to the other room participant.
- The manual version lookup contacts GitHub after an explicit user action.
  The owner must decide how that outbound request maps to Play's data-sharing
  categories before submitting the form; do not describe the app as having no
  network traffic.
- Diagnostic sharing uses Android's system Sharesheet. The user selects the
  receiving app or destination; TrainChat does not receive a copy of the
  exported log.
- This draft does not mark any Play Console checkbox. Verify current Play
  definitions, release dependencies, privacy-policy URL, target audience, and
  developer account details before submission.
