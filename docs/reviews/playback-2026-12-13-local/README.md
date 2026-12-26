# Local synchronization run 12/13/2026
Applies to G1 (p95 acceptance). Base:
`707d3b79324976c2086f8aab2273cbc74e3c4793` plus local diff
G3 (synchronization code has not changed). APK - `e6da678e1d7663f699c99f503851c7b4408af984c00c99f242619491fb852b91`.
Video - `91af68da819a9c0caab06c6c21414e6ebdb378ff28fee90e1f937165bc1007c6`.
Rewind threshold - 120 ms.
Stable stand: two API 36 emulators (`TrainChat_API36b` - host,
`TrainChat_API36` - guest). Scenario: start, rewind approximately after
14 s to 10 s forward, pause after 8 s, another 3 s of recording. Calibration at
speed 1.0 is performed before each paired run.
## Results on a stable stand
| Run | Mode | Counts | p95 historical/calibrated | Host/Guest Tilt | First stable series after seek | After stopping |
|---|---|---:|---:|---|---:|---:|
| 1 | Regular | 138 | 47 / 47 ms | 0.999993 / 1.000019 | 0.35 s | −2 ms |
| 2 | Regular | 137 | 73 / 73 ms | 0.999981 / 0.999991 | 0.42 s | +14 ms |
| 1 | Energy saving | 137 | 40 / 40 ms | 0.999935 / 0.999997 | 0.36 sec | −11 ms |
| 2 | Energy saving | 137 | 54 / 54 ms | 1.000035 / 0.999903 | 0.35 s | −48 ms |
Both modes give p95 ≤ 100 ms in two independent repetitions. The historical
and calibrated methods agreed to within a millisecond. Median
differences on pause - from −76 to +7 ms, after stopping both players -
from −48 to +14 ms.
## Unstable stand API 31 / 36
On pair `API 31` - host, `API 36` - guest received p95 496 and 901 ms
(normal and power saving). When exchanging roles - 181 ms, but the slope of
guest API 31 was 0.88231.
Reason - media clock of the API 31 emulator: slope 0.88-0.90 instead of 1.0.
On API 36 slope 0.9999–1.00005. The slow player accumulates a lag of
from the anchors calculated using `elapsedRealtimeNanos`; p95 in hundreds of
milliseconds on such a stand describes a defect in the emulator, and not a correction of the
application. The API 31/36 pair is not suitable for acceptance measurements; tracks
saved as a separate unsuccessful attempt.
## Artifacts and repetition
- `api36-normal/`, `api36-normal-2/` - normal mode on API 36 / 36;
- `api36-power-saving/`, `api36-power-saving-2/` - energy saving;
- `normal/`, `power-saving/`, `swap-normal/` - runs with API 31;
- in each catalog: `host.tsv`, `guest.tsv`, both calibrations,
`playback.tsv`, `metadata.json` and instrumentation logs.

```powershell
$env:ANDROID_HOME = 'C:\Android\Sdk'
.\gradlew.bat -I tools/playback_probe/init.gradle :app:assembleDebug :app:assembleDebugAndroidTest --no-configuration-cache
python -B tools/playback_probe/run.py --host emulator-5562 --guest emulator-5560 --video C:/Temp/trainchat-plan-14/clip.mp4 --mode normal --output docs/reviews/playback-2026-12-13-local/api36-normal-2
python -B tools/playback_trace.py docs/reviews/playback-2026-12-13-local/api36-normal-2/playback.tsv --calibration docs/reviews/playback-2026-12-13-local/api36-normal-2/host-calibration.tsv docs/reviews/playback-2026-12-13-local/api36-normal-2/guest-calibration.tsv
```

Repeating with `--mode power-saving` gives the second row of the table. To check
API 31 use `--host emulator-5558 --guest emulator-5560`; the result
will contain the same media clock defect and should not be accepted.
