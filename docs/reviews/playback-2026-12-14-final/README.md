#G1. Test synchronization series 12/14/2026
Refers to section G1 of the plan. Base: `707d3b79324976c2086f8aab2273cbc74e3c4793`
plus uncommitted working tree diff (G3), synchronization code has not changed.
Stand - two API 36 emulators: `TrainChat_API36b` - host, `TrainChat_API36` -
guest. Physical phones did not participate.
## Stand
| Parameter | Value |
|---|---|
| Model | `sdk_gphone64_x86_64`, Android 16 (API 36) |
| Video | `C:/Temp/trainchat-plan-14/clip.mp4`, SHA-256 `91af68da819a9c0caab06c6c21414e6ebdb378ff28fee90e1f937165bc1007c6` |
| Corrective rewind threshold | 120 ms |
| Modes | `normal` and `power-saving` (TrainChat setup) |
| Android low_power/zen | `0` / `0` on both emulators before the series |
| Script | start, seek +10 s after 14 s, pause after 8 s, stop after 3 s |
Threshold p95 calibrated discrepancy - 100 ms. The series criterion is four
suitable runs in a row.
## Suitability limits of the stand

Recorded before the first test series according to control calibrations of past
runs on the same pair:
| Indicator | Border | Rationale |
|---|---:|---|
| Minimum RTT of clock alignment | ≤ 50 ms | in runs 13–14.12 best RTT 27–31 ms |
| Media clock tilt at `speed = 1.0` | 0.9990–1.0010 | at API 36 it was 0.9999–1.00005; API 31 with a slope of 0.88 is not included in acceptance |
| p95 calibration balance | ≤ 15 ms | past values ​​5.4–5.9 ms, margin to threshold 100 ms |
| Minimum pairs of samples in a stable sample | 120 | past 137–138 |
If a run exceeds the boundaries of the stand, it is saved as an unsuccessful attempt
with a reason and repeated. If a valid run gives p95 > 100 ms, the
series is considered unsuccessful and, after diagnostics, is repeated in its entirety.
## Results
| Run | Mode | Count | p95 raw / calibrated, ms | Host/guest slope | RTT, ms | First series / sustainable | Pause, ms |
|---|---|---:|---:|---|---:|---|---:|
| normal-1 | regular | 138 | 67 / 67 | 0.999999 / 0.999867 | 29.1 / 29.5 | 0.31 s / not confirmed | −9 |
| power-saving-1 | energy saving | 138 | 28 / 28 | 1.000077 / 0.999985 | 29.4 / 28.7 | 0.33s / 0.33s | +33 |
| normal-2 | regular | 138 | 36 / 36 | 0.999916 / 0.999953 | 29.9 / 28.8 | 0.31 s / not confirmed | +3 |
| power-saving-2 | energy saving | 138 | 19 / 19 | 1.000160 / 1.000108 | 28.9 / 28.4 | 0.40 s / not confirmed | +8 |
All four runs are good: clock alignment RTT 28.4–29.9 ms at
50 ms boundary, slopes 0.999867–1.000160 at 0.9990–1.0010 tolerance, p95 remainder
calibration 5.4–5.8 ms at 15 ms boundary, 138 sample pairs at 120 minimum.
Calibrated p95 in all runs below 100 ms; criterion G1 is fulfilled. pauses. This does not affect p95 -
the excesses are short, but to diagnose behavior after seek,
`playback.tsv` and player events (`*-events.tsv`).
APK of all four runs are recorded: SHA-256
`625e8b92a005a2d8e7bd89f7dccd8f6823ba6e72774c8d3d672ea52653f33483`.
Metadata (`metadata.json`) contain repository SHA `707d3b7`, video hash,
API and attempts to combine clocks.
## Repeat

```powershell
$env:ANDROID_HOME = 'C:\Android\Sdk'
.\gradlew.bat -I tools/playback_probe/init.gradle :app:assembleDebug :app:assembleDebugAndroidTest --no-configuration-cache
python -B tools/playback_probe/run.py --host emulator-5558 --guest emulator-5554 --video C:/Temp/trainchat-plan-14/clip.mp4 --mode normal --output docs/reviews/playback-2026-12-14-final/normal-1
python -B tools/playback_trace.py docs/reviews/playback-2026-12-14-final/normal-1/playback.tsv --calibration docs/reviews/playback-2026-12-14-final/normal-1/host-calibration.tsv docs/reviews/playback-2026-12-14-final/normal-1/guest-calibration.tsv
```

For the second run, repeat with `normal-2`, for energy saving - with
`--mode power-saving` and catalogs `power-saving-1/2`.
