# Stage 2. Emulator stand - 12/14/2026
Testing performed on Windows, Android Emulator 37.3.10.0. Acceptance - only
emulators. Local materials: `C:\Temp\tc-release-240\stage2\2026-12-14-01`.
## AVD and roles
| AVD | Serial | API | Image | Device | Role |
|---|---|---|---:|---|---|
| `TrainChat_API31` | `emulator-5554` | 31 | `google_apis/x86_64` | Pixel 5, 2 GB | debug-set; host in checking rooms |
| `TrainChat_API36` | `emulator-5556` | 36 | `google_apis/x86_64` | Pixel 7, 4 GB | debug-set; guest checking rooms |
| `TrainChat_API36b` | — | 36 | `google_apis/x86_64` | Pixel 7, 4 GB | reserve for G1 probe pair |
Both AVDs are loaded (`sys.boot_completed=1`), TrainChat is installed in version
`2.3.3-dev` (`versionCode 35`). To separate the sets, snapshots were saved:
- `stage2-clean` - state before installing the application;
- `stage2-debug` - debug APK, permissions and room check data.
Before the signed set, `stage2-clean` is restored, then at stage 5
2.3.3 is installed. The debug set is not mixed with the signed one.
## Network
Both AVDs are connected to a common virtual network `AndroidWifi`:
| AVD | wlan0 |
|---|---|
| `emulator-5554` | `10.0.2.16/24` |
| `emulator-5556` | `10.0.2.17/24` |
Check in both directions: ping 2/2 packets, RTT 1.5–2.3 ms. The room is being created
on an existing network, the access point has not been used.
## Test files
| File | On host | Size | SHA-256 | On AVD |
|---|---|---:|---|---|
| `clip.mp4` | `C:\Temp\trainchat-plan-14\clip.mp4` | 6 406 124 | `91AF68DA819A9C0CAAB06C6C21414E6EBDB378FF28FEE90E1F937165BC1007C6` | `/sdcard/Movies/clip.mp4` |
| `alternate.mp4` | `C:\Temp\tc-sync.mp4` | 6 930 224 | `F48F11D579278C42EECAF698DB8AF1E73FF3FBB251A226F9F4F2F0ED0889E9F5` | `/sdcard/Movies/alternate.mp4` |
| `trainchat-test-photo.png` | `C:\Temp\tc-release-240\stage2\2026-12-14-01\trainchat-test-photo.png` | 155 615 | `815BF9E52B580A8AED230C6B142ECF0EA1A502EAD6C209A6D3991ED5DB5AA849` | `/sdcard/Pictures/trainchat-test-photo.png` |
The hashes on both AVDs matched the host; the first file is the same byte byte.
Duration: `clip.mp4` - 61 s, `alternate.mp4` - 83 s. For L-01, a long
video is not required: according to the plan, a repeat of `clip.mp4` is planned in advance from the beginning of
to the end of the file within 45 minutes.
## Checking the rooms
1. API 36 created a room on the public network: the QR and address `wlan0:
10.0.2.17` were displayed. The room is closed.
2. API 31 created a room: QR and address `wlan0: 10.0.2.16`.
3. API 36 entered using the room code, the host confirmed the guest. Both sides showed
“Connected”, the guest - `sdk_gphone64_x86_64`.
4. Both parties can create a room; after checking, the applications are stopped.
Room and QR codes are not transferred to the report.
## QR

- A valid QR is generated from the current room code (screenshot of the screen with QR
is blocked by `SecureScreen`).
- Guest AVD started with `-camera-back imagefile:<qr.png>`; the ZXing
scanner recognized the code, started connecting, and the host confirmed the entry. The path has been verified.
- A separate incorrect QR has been prepared. Re-opening the camera on API 36
caused the emulator to crash: `VK_ERROR_OUT_OF_DEVICE_MEMORY` (Vulkan host).
AVD restored from `stage2-debug`; erroneous QR is repeated in C-01 on
cold start. This is a stand blocker, not an application defect.
- The manual path using the room code has been tested and works without a camera.
## Stage summary
- [x] AVDs are loaded, APIs and roles are recorded.
- [x] The shared virtual network works in both sides.
- [x] Test files uploaded and verified against SHA-256.
- [x] Valid QR and manual code verified; the erroneous QR was moved to C-01
due to a limitation of the emulator with `imagefile`.
The next step is stage 3: checks, version 2.4.0/36 and PR.
