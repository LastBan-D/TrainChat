# Incremental BLE branch engineering audit

Status: partial review; not a release sign-off. Baseline 3d24c70, first
candidate d1fd82d83c4d58908027c3cac704139b0212c548. The findings below separate
source-confirmed failure paths from observed emulator symptoms. A regression
test in the tree is not evidence that it passed.

| ID | Priority | Component / failure path | Candidate correction and regression |
| --- | --- | --- | --- |
| PERF-01 | P1 | SwitchableTransport, SecureChannel, BleLink: non-preemptible 40,000-byte photo frames and multiple bulk producers can delay ordinary sends. Historical emulator traces establish multi-second delay, not the relative costs of each layer. | Per-peer FIFO/bulk admission and trial smaller outgoing chunks; PeerFrameWriterTest, ChatInterruptedSendTest, ImageChunkAssemblerTest, paired playback metrics. |
| PERF-02 | P2 | ChatScreen/ChatEditor: text submission remains disabled while the photo send suspends. | Separate photo-in-flight and submit state; preserve newer draft. UI-level regression still needed. |
| SYNC-01 | P1 | SyncEngine local pause hold uses a host-clock estimate to decide whether a paused anchor acknowledges the action. Clock asymmetry can reject a legitimate pause confirmation and leave future Play ignored. Historical intermittent test failure is consistent with, but not proven to be, this precise cause. | Authenticated causal signature acknowledgment; SyncEngineTest covers biased clock, matching/mismatching proofs and stale playing anchor. |
| MEAS-01 | P2 | BlePairMedia and tool report: unequal photo load between modes, estimated one-way delay can be negative, position error is relative to an anchor. | Equal no-photo and photo cases, per-command acknowledgments, raw estimates and half-RTT bounds, p90. Python negative-observation regression. |
| SEC-01 | P1 | SecureChannel.send: sealing advances implicit nonce before raw write. A cancelled or failed write can leave a Ready channel after uncertain delivery. | Fail closed after post-seal write failure, preserve cancellation; SecureChannelTest covers stalled write cancellation and failed write. |
| CHAT-01 | P2 | ChatRepository: 64 striped outgoing mutexes serialize unrelated message IDs, potentially blocking text or a new room generation behind a photo. | Refcounted lock per active room generation and message ID; ActiveMessageLocksTest and ChatRepositoryTest cover collision, waiting and cleanup. |

Additional test finding TEST-01 (P2): AppNavHost consumes RoomClosed and
resets to Idle; paired cold/history guest tests previously subscribed after
the final response to the host, allowing a real close event to be missed.
Subscribe before sending that response, still require actual RoomClosed
and cleanup. First candidate API 36 -> 31 failed only cold close
([report](https://github.com/LastBan-D/TrainChat/actions/runs/53285242563/artifacts/18461440549));
the source race is confirmed, but the trace does not establish whether the
event was missed or the remote Bye itself was lost. Keep both hypotheses.

Further evidence: the first 36/36 full-room phase passed but photo-active
Play still took 5759/6417 ms; screen phase failed after history load. See
[performance results](ble-performance.md). PERF-01 remains open; a
second candidate adds transport drain receipts rather than treating the
8 KB trial as a proven optimization. The screens failure is NOT REPRODUCED
locally and remains open, not presumed a transport or sync failure.

Additional review candidates after a3ac0f1:
- HIST-01 (P2), RoomHistoryRepository.remember: legacy port/address are
  included in entry matching, so rejoining the same PSK+role after BLE
  normalization creates a duplicate. Match by room PSK and role, retain
  existing record ID and pinned signing key. Regression covers old address,
  port, credentials and persistence after restart; other roles remain distinct.
- INPUT-01 (P2), PairingPayload.decode and JoinRoomScreen: manual paste was
  unbounded before split/Base64 parsing. Reject at 4096 characters (well
  above a valid bounded QR) and prevent oversized UI input; test exact
  limit and malformed oversized input.
- SYNC-02 (P2), SyncEngine.correctionFor/errorMsFor and DriftController:
  invalid local positions can overflow subtraction; abs(Long.MIN_VALUE)
  stays negative and could be treated as a small error. Reject positions
  outside the supported range and handle the extreme drift explicitly.
  Boundary regressions cover negative and overflowing positions. No
  production occurrence is established.
- Screens failure after restored history: add anonymous preparation milestones
  to distinguish local readiness, peer media match and barrier. No timeout or
  assertion relaxed.

- SYNC-03 (P2), SyncCoordinator.applyPositionCorrection: every repeated
  rate correction cancelled and restarted the four-second reset job.
  While anchors continue arriving, even one correction window can extend
  indefinitely. Keep the timer for the current player/window while the
  rate is refined. Regression repeats the correction after three seconds
  and checks that speed returns to 1.0 at the original deadline.
  Requires CI verification.

All corrections are candidate FIXED pending the checks for their exact SHA.
No P0 issue was established in this partial review. Do not infer absence of
defects in unreviewed components.

## Review map

- Focused review: peer transport and framing (BleLink, BleTransport,
  FrameChannel, FrameCodec, Link), host/guest connection establishment and
  liveness, connection teardown paths, secure channel, message session,
  message serialization, image assembly, send/retry/edit/delete paths,
  sync engine/math/coordinator, playback event binder and pause guards.
- Selected review: chat editor and screen, image compressor/storage, media
  probe, player guard and session wrapper, app initialization/lifecycle,
  service and notification entry points, Android manifest, atomic writer,
  history state lock, selected media readiness/probe helpers and pairing parser.
- Additional focused source review: notification action gateway and receivers,
  notification coordinator and visibility, session restore policy,
  encrypted file format, install token cipher, thumbnail cache,
  baseline profile and ProGuard configuration. A stale content-intent
  navigation target is still a hypothesis, not a confirmed failure.
- CI/tools: BLE workflow and existing paired instrumentation/controller,
  CI workflow, acceptance script, Python metrics and tests, project versions.
- Not exhaustive: bounded history store internals, all migration/cipher
  paths, all remaining Compose screens and resource accessibility,
  complete notification lifecycle, all media selection and preparation
  paths, every test case, dependency advisories, baseline profiles/R8,
  physical device power/permissions and long-duration behavior.

## Evidence and environment

- Baseline: [push CI](https://github.com/LastBan-D/TrainChat/actions/runs/53232555320),
  [PR CI](https://github.com/LastBan-D/TrainChat/actions/runs/53232558759),
  [BLE attempt 2](https://github.com/LastBan-D/TrainChat/actions/runs/53232555359).
- First candidate: [push CI](https://github.com/LastBan-D/TrainChat/actions/runs/53285242591),
  [PR CI](https://github.com/LastBan-D/TrainChat/actions/runs/53285248149),
  [paired BLE](https://github.com/LastBan-D/TrainChat/actions/runs/53285242563).
- First candidate push: 1954 JVM passes, 146 Python tests, Android Lint and
  six JaCoCo gates passed (line 94.43%, instruction 93.05%, class 93.32%,
  method 92.70%, branch 83.53%, complexity 80.17%). Build job stopped at
  ktlint: missing blank line before a declaration comment in ChatRepository.
  Formatting correction included in the next candidate.
- Local JDK 21, Python, FFmpeg available; Android SDK, adb, emulator,
  KVM and Gradle distribution unavailable. Python suite 147 tests passed
  during review, localization and whitespace checks passed. JVM/Android
  acceptance requires hosted CI.
- Source scan found the production Bluetooth socket transport, no Wi-Fi
  application connection path; update checking remains separate HTTP.
- See [performance investigation](ble-performance.md) for limitations
  (especially new chunk layout and timing uncertainty).

Remaining work: confirm all candidate checks, measure comparable load
before/after, repeated guest pause/host play, multi-photo and bidirectional
stress, remaining review map and four-API matrix. Physical phones are required
for radio behavior and real battery consumption.

## Follow-up evidence on c3cdfc49

[CI push](https://github.com/LastBan-D/TrainChat/actions/runs/53287606572),
[CI PR](https://github.com/LastBan-D/TrainChat/actions/runs/53287612758):
1965 JVM tests executed, one failed because the existing history test expected
legacy address/port to distinguish rooms with identical PSK and role.
Update the regression to require stable ID, updated fields, and distinct
PSKs/roles, rather than the obsolete identity contract. Both API 31 and
API 36 instrumentation jobs passed on push and PR; CodeQL and Dependency
Review passed. Coverage, lint and APK steps were not reached in these runs.

SYNC-04 (P1), SyncCoordinator/SyncEngine: remotely applied corrective Seek
called noteLocalChange(), making the application time look like a local
user action. A newer host anchor with an earlier publish timestamp could
be discarded even on an ordered session. Consume only the applied anchor,
preserving the true local action timestamp. Regression covers a newer
anchor published before the guest's correction. The actual BLE seek timeout
on c3cdfc49 is not conclusively attributed to this path. See
[performance results](ble-performance.md).

## Follow-up evidence on e3d3a7c3

[Push CI](https://github.com/LastBan-D/TrainChat/actions/runs/53318249748):
1967 JVM tests, Android Lint and all six coverage gates passed. Line 94.41%,
instruction 93.00%, class 93.43%, method 92.78%, branch 83.46%,
complexity 80.21%. Build stopped at a ktlint missing-braces rule in the
new Seek observation test; no APK or detekt result from that build.
The braces correction is included in the next candidate.

CHAT-02 (P1), ChatScreen and ChatRepository: after photo compression,
the send was owned by the screen's coroutine scope. Leaving the chat to
watch the movie cancelled the operation, even though its durable message
had already been created. Transfer ownership moves to the repository
after compression, with at most two editor photo operations admitted.
The editor may stop awaiting the result without stopping the transfer.
Repository close cancels accepted transfers; the normal room-generation
guard still prevents sends to a replacement session. Two deterministic
gated-transport regressions exercise cancellation of the editor and close
with both slots occupied. FIXED candidate, pending hosted checks and
navigation integration regression.

- PERF-03 (P1): a missing drain Pong was reported to the photo caller
  while MessageSession stayed Ready until the independent heartbeat
  watchdog. e3d3a7c3 36/36 report shows the guest applied the loaded
  Seek but acknowledgment and later decoded traffic stopped in both
  directions; socket write calls had returned. At the existing bounded
  bulk timeout mark the ready session Failed to trigger normal
  ConnectionManager close/reconnect. Regression drops Pong after
  handshake. Add raw read/header timing to localize any subsequent
  failure. FIXED candidate for recovery latency, not verified and not
  a proven fix for the underlying transport stall.
