# BLE responsiveness investigation

Starting point: 3d24c70. See [historical results](ble-emulator-results.md).
Same build on both phones remains the supported BLE configuration.

## Findings from source inspection

- Photo payloads use CBOR (not JSON), but the JPEG itself is Base64. A logical
  chunk is signed, then serialized and encrypted. Each peer's FIFO send lock
  spans the secure channel and blocking BluetoothSocket write. A complete
  40,000-byte chunk cannot be preempted; multiple photo producers can also
  contend with short playback and chat frames. The historic timings establish
  a symptom, not the individual contribution of each layer.
- ChatScreen's editor previously held the text submit flag for the entire
  photo operation, independently of BLE latency.
- A guest local pause requires a fresh paused host anchor before subsequent
  playing anchors are accepted. Freshness uses the estimated host clock.
  An asymmetrically delayed Pong can place the estimated local action after
  the host's legitimate confirmation, leaving the pause hold in effect.

## Candidate changes (verification pending)

- Separate bulk admission from ordinary FIFO admission. At most one photo
  chunk waits for the FIFO peer writer, which also preserves progress of a
  waiting photo under sustained ordinary traffic. There is no separate frame
  copy or background busy loop. Up to 16 ordinary producers are admitted,
  excess callers suspend; producers still own their payloads. Encryption
  counters and the raw writer are unchanged.
- Trial 8,000 UTF-8 bytes per outgoing chunk; the receiver still accepts
  40,000-byte legacy chunks. At the supported maximum of 240,000 Base64 chars
  (180,000 decoded bytes) there are 30 new chunks, below the existing cap 64.
  Initial send and retry share the sizing rule. Only a matching durable
  incomplete incoming record can restart assembly with a different layout;
  old slots are discarded. An older receiver with an in-progress legacy
  layout may need its existing timeout before a differently chunked retry.
  More chunks cost more per-frame signatures and operations; measure before
  declaring this superior to the previous size.
- A host repeats the verified signature of its last applied guest PAUSE in
  authenticated anchors. A guest matches its outstanding pause signature;
  this proves ordering independently of clock estimate. Legacy anchors
  retain timestamp checks; audio pause protection remains. The signature
  is not logged. This is additive CBOR data, not a change to crypto.
- Separately measure no-photo and photo cases for both power modes, verify
  Play, Seek and Pause individually, and retain raw negative one-way
  estimates alongside conservative half-RTT bounds and local roundtrips.
  Photo-active flags indicate the photo coroutine has not returned (possibly
  waiting for Read), not that radio transmission was definitely active.
  Clock bounds assume stable clocks since the selected median sample and
  include millisecond rounding; they are not statistical confidence limits.

## Additional audit candidates

- The secure send counter advances before the raw write. Any post-seal
  cancellation or write failure now closes the session rather than attempting
  another frame with an ambiguous implicit nonce. This is safe even if no
  bytes were written.
- Outgoing operations are locked by active room generation and message ID,
  not one of 64 hash buckets. A photo cannot block unrelated text solely
  because its ID hashes to the same bucket. Entries are released on cancellation.
- Opt-in paired instrumentation records anonymized phase durations and sizes
  for per-peer queue, encode, seal, socket queue/write, open and decode.
  Production leaves the sink unset. The Python report groups phase durations
  by role and frame-size band. These are aggregate durations, not correlated
  end-to-end frame traces.
- Text latency is sampled without photo load and concurrently with playback
  commands in the photo trial.


## First paired results: d1fd82d (2027-01-02)

[Run](https://github.com/LastBan-D/TrainChat/actions/runs/53285242563),
[36/36 report](https://github.com/LastBan-D/TrainChat/actions/runs/53285242563/artifacts/18461456478),
[36/31 report](https://github.com/LastBan-D/TrainChat/actions/runs/53285242563/artifacts/18461440549).
36/36: 15/16 phases; full room passed, screens timed out after history
loaded on both roles. 36/31: 5/6 phases; guest cold-room close timed out,
other phases passed. No retry is credited as a fix.

| Metric (estimates in ms) | Eco | Normal |
| --- | ---: | ---: |
| No-photo commands, n | 6 | 6 |
| No-photo median / p95 | 41 / 54 | 40 / 50 |
| No-photo Play / forward Seek / Pause | 41 / 50 / 40 | 50 / 35 / 43 |
| Photo-active Play | 5759 | 6417 |
| Photo-active Play acknowledgment roundtrip | 5877 | 6535 |
| Later Seek / Pause / text (photo no longer active) | 53 / 32 / 110 | 44 / 53 / 100 |
| 164925-byte JPEG to Read | 6347 | 6948 |
| Anchor error median / p95 (n=50) | 86 / 94 | 93 / 98 |
| Three consecutive readings below 90 ms | 820 | not observed in 5 s |

The clock bound was 17 ms from one selected sample; not a confidence
interval. Other photo-to-Read observations: 3724 B in 379 ms, 47484 B in
2017 ms, 73771 B in 2683 ms, interrupted 143926 B in 7117 ms with integrity
and no duplicate. Unlike the historic run, both modes show the same severe
Play delay when photo-active. The 8 KB/FIFO change alone is **insufficient**.
The measurements do not identify which layer accounts for the remaining delay.

### Next candidate: drain-controlled bulk admission

Investigate transport backlog beyond the app mutex. After each photo chunk,
send an ordinary authenticated Ping with a reserved negative nonce. Wait
for its matching Pong **outside** the sequential writer, but inside the
single bulk-admission gate. The ordered session receiver has then decoded
the preceding frame; this is not a durable image or read acknowledgment.
No new message type, no change to signature/nonce rules, no new periodic
traffic, and the existing Ping/Pong response is compatible. All Pongs remain visible to the existing liveness observer; clock sync
only accepts its own pending nonce. Bulk probes start at -1 and decrease,
while heartbeat starts at Long.MIN_VALUE and increases. A missing receipt fails
the operation after 15 seconds; cancellation and session close release the
slot. Additional frames and delay may increase photo time and radio work;
measure this trade-off, do not claim a battery improvement. Regressions
cover writer fairness while waiting, matching/mismatching receipt, timeout,
cancellation, and close. Trace socket and receipt intervals in the new run.

## Remaining measurement work

Add multi-photo and bidirectional trials, repeated rapid pause/play cycles,
actual simultaneous player positions. Compare
against an instrumented baseline under identical conditions. Physical
devices are necessary for energy and real-world radio conclusions.

## Drain-controlled candidate: c3cdfc49 (2027-01-02)

[Run](https://github.com/LastBan-D/TrainChat/actions/runs/53287606587),
[36/36 report](https://github.com/LastBan-D/TrainChat/actions/runs/53287606587/artifacts/18461744193),
[36/31 report](https://github.com/LastBan-D/TrainChat/actions/runs/53287606587/artifacts/18462630017).
36/31 PASS 6/6. 36/36 had 10 PASS, 1 FAIL (full room), 5 NOT RUN
(missing prerequisite). The eco photo-active Play and text were both applied,
but the next Seek timed out; normal-mode and reconnect/image retry were not
reached. Do not treat this partial run as a performance acceptance.

| Observation | Result |
| --- | ---: |
| Eco no-photo commands n / median / max (excluding text) | 6 / 33.5 / 40 ms |
| Eco no-photo text | 93 ms |
| Eco photo-active Play estimate / ack RTT | 669 / 729 ms |
| Eco photo-active text estimate / ack RTT | 255 / 479 ms |
| Eco photo-active forward Seek | timeout (20 s) |
| JPEG 3724 / 47484 / 73771 / 164925 B to Read | 362 / 2018 / 2790 / 9429 ms |
| Eco anchor error n / median / p95 / max | 50 / 95.5 / 101 / 102 ms |

Compared with d1fd82d, the observed photo-active Play estimate fell from
5759 to 669 ms. Sample size one; not a p95 claim. The text was concurrently
active in this candidate and cannot be compared directly to the sequential
post-photo text in d1fd82d. Selected production clock sample count 1,
bound 17 ms. No three consecutive anchor errors under 90 ms within 5 s.

Host timing for 43 large frames: socket write median 71 µs, p95 846 µs,
max 2770 µs; encode median 423 µs, seal 159 µs. Bulk receipt median
203580 µs, p95 242160 µs, max 430661 µs. Host peer queue median
21 µs, p95 14290 µs, max 123729 µs (112 samples, includes all categories).
Fast socket writes and much slower receive receipts demonstrate that returning
from write is not evidence that the peer has drained the frame. The trace
cannot separate lower-layer buffering, radio scheduling and receiver handling.
Receipt pacing reduced the observed backlog at the cost of increased photo time.

Seek measurement investigation: a playing anchor is projected forward to
the current clock time, so polling for position within 500 ms of its
unadvanced target can miss a successfully applied delayed seek. New test
requires an actual ExoPlayer seek discontinuity and verifies position against
the projected matching host anchor with the same 500 ms tolerance. It
records anonymous position evidence; the previous timeout's cause is not
proven. Separately, a guest's corrective seek previously advanced the
local-user-action timestamp and could reject a newer host anchor already
in transit. Consume the applied anchor without advancing that timestamp.

## Expanded paired measurement candidate

The extended full-room phase now requests the same one-photo, concurrent
two-photo and bidirectional transfers in both playback modes. Each Play,
Seek and Pause requires separate receiver evidence; concurrent text and
photo coroutine activity are recorded. Activity is not proof of radio
occupancy. A synthetic valid JPEG with an APP15 padding segment tests the
exact 180000-byte transport cap (240000 Base64 bytes), with receiver hash
and byte count verification. The existing reconnect/photo retry is retained.

Each mode also exercises five guest-pause/host-play intervals (50, 100,
300, 1000 and 5000 ms), measured after the host observes the guest pause.
Both participants must observe the intermediate paused and resumed states.
The test records same-clock intervals and confirms only paired completion
markers; these are not exact guest-to-host action delays.

Independent diagnostic clock alignment samples device boot uptime through
eight ADB round trips per device before and after the full-room phase.
The minimum-RTT sample gives a runner-monotonic midpoint estimate with
half-RTT plus 5 ms (proc uptime rounding) uncertainty. Offset changes
outside combined bounds invalidate the cross-device estimate. Separate
boot-clock samples of both actively playing ExoPlayers are paired within
75 ms, projecting the host position by measured speed; signed and absolute
differences, eligible/matched counts, and alignment bounds are retained.
This is an estimate, not a simultaneous hardware timestamp. Missing
alignment or samples are reported rather than imputed. Production clock
calibration frequency is unchanged.

Opt-in signing and history-commit durations complement the existing
serialization, encryption, writer, and receipt probes. All use bounded
fixed phase names and sizes, not message content or keys. These scenarios
and probes require a successful hosted integration run before conclusions;
local Python metric regressions pass (150 tests).

## e3d3a7c3 paired run (2027-01-02)

[Run](https://github.com/LastBan-D/TrainChat/actions/runs/53318249752),
[36/36 report](https://github.com/LastBan-D/TrainChat/actions/runs/53318249752/artifacts/18474127447),
[36/31 report](https://github.com/LastBan-D/TrainChat/actions/runs/53318249752/artifacts/18474656173).
36/31 PASS 6/6 again. 36/36: 10 PASS, 1 FAIL (room), 5 NOT RUN.
One-photo eco test reached the actual matching Seek event after Play and
text, but the host did not receive the Seek acknowledgment. No Pause or
normal-mode measurement; no final photo receipt, reconnect or screens.

| Observation | Result |
| --- | ---: |
| Eco no-photo Play / forward / Pause / back / resume / guest pause | 39 / 42 / 36 / 35 / 34 / 39 ms |
| Eco no-photo text | 88 ms |
| Eco photo-active Play / ack RTT | 69 / 210 ms |
| Eco photo-active text / ack RTT | 155 / 364 ms |
| Eco photo-active Seek / ack RTT | 188 ms / missing |
| Eco anchor error n / median / p95 / max | 50 / 91 / 96 / 97 ms |
| JPEG 3724 / 47484 / 73771 B to Read | 310 / 1903 / 2703 ms |

Clock bound ±18 ms, one production clock sample. No 3 consecutive errors
under 90 ms. No physical energy claim. The actual seek observation was
anchor 62000 ms, applied 62170 ms and projected 62171 ms. After this,
the guest wrote its 457-byte acknowledgment; the host wrote another bulk
frame, Ping and anchor; both sides wrote heartbeat frames. No subsequent
decoded frames were observed. Host large-frame writes median 87 µs
(n=17), bulk receipts median 195088 µs (n=17). Socket write completion
alone cannot establish successful BLE transfer; the trace is consistent
with a bidirectional transport stall, but does not locate the loss in
Netsim, BluetoothSocket, framing or decryption.

Next candidate records raw frame header and completed socket-read
durations (including idle wait) before decryption. A ready session that
exceeds the existing 15-second photo drain receipt deadline now enters
Failed so the existing connection manager closes the channel and
reconnects; this is bounded recovery, not proof the underlying stall
is eliminated. A virtual-time test drops the receipt after a real
MessageSession handshake and requires Ready before the deadline and
Failed after it. No change in normal heartbeat frequency. Both modes'
unloaded commands and repeated pause cycles now precede the load stress
so a subsequent bulk stall cannot suppress all normal-mode evidence.
