# Synchronization of players: analysis of traces from 12/14/2026
Report on item P1 “Synchronization of players” from plan 14.12 (completed by
recorded in git history, continuation - [single plan, section G1](../../PLAN.md)):
recalculation saved traces, checking the recorded metrics and searching for the reason for the discrepancy in the
transmission plan (ibid.). There are no new measurements on the device here.
## What is recalculated
Initial data - two traces taken on emulators (host `host_api31`, guest `guest_api36`)
before correcting the order of subscriptions `59d541c`:
- [2026-12-14-playback.tsv](2026-12-14-playback.tsv) - normal mode;
- [2026-12-14-playback-power-saving.tsv](2026-12-14-playback-power-saving.tsv) - energy saving.
Recalculation is performed by `tools/playback_trace.py` with the method from the plan:
- the guest’s count is compared with the nearest host’s count, limit 75 ms;
- the host’s position is reduced to the moment of the guest’s count taking into account speed;
- the first 4 s after start are excluded, rewind window ±(1...3) s, buffering
(`player_state = 2`), samples without playback and without connection.
## Results
| Run | Counts in a stable sample | p50, ms | p95, ms | max, ms | On pause | Previously recorded |
|---|---|---|---|---|---|---|
| normal mode | 134 | 137 | **250** | 258 | −11 | 253 at 93 points, pause 16 |
| energy saving | 129 | 274 | **396** | 427 | 0 | 301 by 92 points |
The number of samples and p95 of the normal mode are reproduced within 3 ms. For the
energy saving mode, the recalculation gives noticeably more than what was recorded (396 versus 301), so the
old values ​​253/301 cannot be considered reproducible: the trace collection script in the
repository is not saved, and the rules for comparing samples in it are unknown. Next,
values ​​from the table are considered reference values ​​- they can be repeated with the command:

```powershell
python tools/playback_trace.py docs/reviews/2026-12-14-playback.tsv
python tools/playback_trace.py docs/reviews/2026-12-14-playback-power-saving.tsv
```

## What the trace shows
### The catch-up after rewinding occurs in jerks
The previously recorded “stable return to within 100 ms in approximately 1.03 s” is not confirmed. In normal mode, rewind is performed at 14.11 s, then:
| Moment, with | Guest - host, ms |
|---|---|
| 14.48 | −124 |
| 15.19 | −97 |
| 16.21 | +43 |
| 16.31 | +64 |
| 17.24 | +161 |
| 18.05 | +144 |
| 19.08 | +99 |
| 19.29 | +98 |
That is, the guest gets into the 100 ms tolerance at 1.08 s after rewinding, but this is not a stable
return: he skips zero and goes ahead by 141–161 ms, remains there for more than
two seconds and returns to the tolerance only at 19 s (about 4.9 s after rewind).
The analyzer considers recovery separately from stable p95. The window starts
with rewind and ends before the next script event. The series lasts
minimum 1 s within a tolerance of ±100 ms, the gap between adjacent samples does not exceed
250 ms. The stable series reaches the end of the window with the same gap limit.
| Mode | First episode | Sustained series until pause |
|---|---:|---:|
| Regular | 1.08 sec | 5.67 s |
| Energy saving | 1.51 sec | Not confirmed |
In energy saving by pause, the discrepancy grows to 427 ms. Stable p95
along the same routes remains at 250 and 396 ms. Calculation regressions are checked by the command
`python -B -m unittest discover -s tools -p test_playback_trace.py`.
This is consistent with the adjustment policy in effect at the time of measurement: `DriftController`
closes the error at a speed of no faster than 50 ms/s and turns on rewinding only from 300 ms,
therefore, the initial 150–430 ms after start, rewind and reconnection remain out of tolerance in seconds.
### Emulator media clocks run at different speeds
Position `currentPosition` grows according to the device's media clock, and not according to the phone's clock.
In tracks, the travel speed is unstable (linear regression of position on track time):
| Segment | Normal Mode: Host/Guest | Energy Saving: Host/Guest |
|---|---|---|
| 2–13 s | 0.999 / 0.988 | 0.990 / 0.979 |
| 15–21 s | 0.968 / 0.985 | 0.936 / 1.034 |
The speed discrepancy varies from second to second by 1–7%. With a difference of 3%, the positions of
diverge by 30 ms per second even without synchronization errors, and with 7% - by 70 ms.
The anchor describes “at the moment of `hostTimeNanos` we were on `positionMs`”, and the guest
extrapolates the position from its clock, that is, it assumes that the host’s media clock go
1:1 with phone clock. On these emulators, the assumption is not fulfilled: the guest either
does not catch up with the host, or overtakes it - exactly the fluctuation −124 → +161 ms from the table above.
There is no separate calibration file for the traces, so it cannot be said that the part p95 -
is a property of the application, not the stand. Until the speed of the media clock is measured and taken into account, the criterion “p95 ≤ 100 ms” cannot be measured correctly on emulators.
## What has been changed

The instant rewind threshold in `DriftController` has been reduced from 300 to 120 ms
(`app/src/main/java/dev/trainchat/sync/SyncMath.kt`). The rationale is from the trace: errors
after start, rewind and reconnection are in the range of 150–430 ms, and the adjustment
speed closes no more than 50 ms/s. Rewinding by 0.12–0.3 s looks like skipping
several frames and ends the catch-up in one cycle. Small discrepancies of 40–120 ms
are still leveled out by speed.
Regression tests:
- `guest closes a quarter-second start offset in one tick` - falls at the old threshold of 300 ms;
- `guest smooths a small offset with speed` - protects against rewind on minor errors.
Tested locally: 410 unit tests, lint, ktlint, detekt and `assembleDebug` green.
Changing behavior requires re-measurement. Reception P1 remains open until the run
on devices with stable media clocks.
## What to do at the next measurement
1. Calibration first: for each device, record how many milliseconds of film
passes in a second of his watch at `speed = 1.0` (position against `elapsedRealtimeNanos`).
Save calibration data next to the track.
2. Read the error on the general media scale adjusted for the measured speed, otherwise
the stand clock difference will fall into p95.
3. Repeat both modes (normal and energy saving) on ​​the same video and
save the original traces. To answer the question “how long does instability last”
, record both the time of the first series in the tolerance and the first stable series not shorter than 1 s.
4. If after calibration p95 remains above 100 ms, look at the catch-up after start and
rewind: this is the only section where the error is consistently greater than 100 ms.
