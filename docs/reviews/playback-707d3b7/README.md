# Accepting synchronization on two emulators
12/13/2026, debug APK from `707d3b79324976c2086f8aab2273cbc74e3c4793`, host
Android API 31, guest Android API 36. The rewind threshold in the assembly is 120 ms.
Both runs used the same APK and MP4. Their SHA-256 and measurements of
system clock differences are saved in [Normal Mode](normal/metadata.json)
and [Power Saving Mode](power-saving/metadata.json).
TrainChat setting is enabled in Power Saving Mode `SettingsStore.powerSaving`
on both emulators. The Android system mode `low_power` was turned off on both.
Instrumented collection opens the player screen through the TrainChat interface.
The host starts playback, after about 14 s it rewinds 10 s
forward, after 8 s it pauses. After the pause, the collection continues for another 3 s.
## Calibration
Before each paired run, both players simultaneously played the same
MP4 without a network session, at speed 1.0. The position and
`elapsedRealtimeNanos` with an interval of approximately 100 ms. Linear regression
uses ready-made playing samples after the first 2 s.
| Mode | Host speed, ms/ms | Guest speed, ms/ms | p95 rest, host/guest | Counts, host / guest |
|---|---:|---:|---:|---:|
| Regular | 1.000128 | 0.999969 | 6.0 / 5.4 ms | 140 / 140 |
| Energy saving | 1.000051 | 1.000007 | 5.3 / 6.3 ms | 140 / 140 |
To combine the scales, the shortest of 12 ADB measurements
`/proc/uptime` on the emulator was used. The best RTT was 33/38 ms in normal mode
and 34/40 ms in power saving mode. A simplified estimate of the uncertainty
of the relative offset based on the sum of half the RTT and the uptime accuracy is about
46–47 ms. The calibrated calculation brings both positions to the middle of the interval
between paired readings. It takes into account the measured velocities when projecting
between samples and stores the accumulated position discrepancy.
## Results

| Mode | Stable sampling samples | p95 historical/calibrated | First series ≥ 1 s / stable | Pause near the command / after stopping |
|---|---:|---:|---|---:|
| Regular | 112 | 381 / 381 ms | Not confirmed | −160 / −3 ms |
| Energy saving | 135 | 315 / 315 ms | Not confirmed | −132 / −5 ms |
Target p95 ≤ 100 ms not achieved in both modes. In normal mode in the
time-calibrated log, the guest was 131 ms behind the median of the
valid pairs in the first second after rewind and 307 ms between that
second and the pause (estimated by the historical matching formula).
The isolated media clock in this experiment is close to 1:1. Establishing the
cause of the delay requires anchor traces and correction decisions on the guest.
Previous traces contained additional reconnection events and
film change events. To evaluate the contribution of the 120 ms threshold, a control repeat is needed
with the old threshold using the same scenario.
## Threshold control and experiment with buffering

The scenario is repeated with loading of the guest diagnostics. `guest-sync.tsv` contains
position, anchor marks, estimated clock offset, error and calculated solution
at the time of reference. These are snapshots of the state, not a log of all
decisions applied. In the 300 ms experiment, the test APK replaced only the threshold controller
of the guest. To rerun the script with this threshold, pass
`--seek-threshold 300`.
| Script | p95 regular | p95 savings | Trails |
|---|---:|---:|---|
| Threshold 120 ms, diagnostics | 349 ms | 377 ms | [regular](diagnostic-120-normal/) · [save](diagnostic-120-power-saving/) |
| Control threshold 300 ms | 549 ms | 538 ms | [regular](diagnostic-300-normal/) · [save](diagnostic-300-power-saving/) |
| Experiment with a look-ahead on the measured duration of guest buffering | 564 ms | 552 ms | [regular](seek-recovery-normal/) · [saving](seek-recovery-power-saving/) |
After several corrective seeks, 2-3 samples of
buffering are visible in the guest trace with an interval of approximately 100 ms, then a new anchor and a new seek.
In the experiment, normal p50 decreased to 86 ms, but p95 worsened in both
modes. The change has been removed from production code. In these runs, the host
calibration varied from 0.9426 to 0.9966 ms/ms, so the difference between the
rows cannot be confidently attributed to threshold or compensation. The next
experiment requires a reproducible load on the host and a check of the frequency of
rewinds, which takes into account the duration of rebuffering.
## Repeat

```powershell
.\gradlew.bat -I tools/playback_probe/init.gradle :app:assembleDebug :app:assembleDebugAndroidTest --no-configuration-cache
$video = 'C:/Temp/trainchat-plan-14/clip.mp4'
foreach ($mode in 'normal', 'power-saving') {
    $out = "docs/reviews/playback-707d3b7-repeat/$mode"
    python -B tools/playback_probe/run.py --host emulator-5558 --guest emulator-5560 --video $video --mode $mode --output $out
    python -B tools/playback_trace.py "$out/playback.tsv" --calibration "$out/host-calibration.tsv" "$out/guest-calibration.tsv"
}
```

MP4 is taken from the local stand. For an accurate repetition, you need a file with SHA-256
`91af68da819a9c0caab06c6c21414e6ebdb378ff28fee90e1f937165bc1007c6`.
Artifacts of each mode include the original `host.tsv` and `guest.tsv`,
, two separate calibrations and a normalized trace `playback.tsv`.
