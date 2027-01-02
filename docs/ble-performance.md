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

## Remaining measurement work

Add multi-photo and bidirectional trials, repeated rapid pause/play cycles,
per-layer send timing and actual simultaneous player positions. Compare
against an instrumented baseline under identical conditions. Physical
devices are necessary for energy and real-world radio conclusions.
