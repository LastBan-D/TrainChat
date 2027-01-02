# BLE transport in TrainChat

This guide describes the experimental branch. Both peers run the same app build and play their own copy of the video. The manual GitHub update check is independent of the room.

## Connection lifecycle

1. [HostServer](../app/src/main/java/dev/trainchat/connect/HostServer.kt) creates or restores the room secret. [BleServer](../app/src/main/java/dev/trainchat/net/BleTransport.kt) opens a secure LE L2CAP listener with a dynamically allocated PSM. The UI publishes the room after advertising starts.
2. One 128-bit service UUID contains the 32-bit TrainChat prefix, 88 bits derived from the room secret and the low byte for the PSM. The guest masks out that byte for discovery and validates the full selector and channel range before connecting. Anyone nearby can observe the selector. It grants no room access.
3. Android may request Bluetooth pairing. TrainChat separately authenticates the session and requests host approval where required. See the [trust model](../SECURITY.md) and [session handshake](../app/src/main/java/dev/trainchat/connect/SessionHandshake.kt).
4. [BleLink](../app/src/main/java/dev/trainchat/net/BleLink.kt) carries length-prefixed frames over socket streams. A write failure closes the link because the peer may have consumed part of a frame. The host can keep listening for later connections. Closing the listener interrupts a pending accept.
5. [GuestConnector](../app/src/main/java/dev/trainchat/connect/GuestConnector.kt) retries transient failures with backoff and discovers the current PSM again. Permission errors and an unavailable radio stop that attempt. Restore access or enable Bluetooth and retry. Old address, port and Wi-Fi fields can remain in serialized history. They do not route connections.

## Timing and traffic

| Operation | Current policy |
|---|---|
| Advertising | Low power, connectable. Wait up to 8 s for startup. |
| Discovery and connection | Filtered scan for up to 12 s per attempt, then up to 45 s for connection. Scanning stops on completion, failure or cancellation. |
| Link | Initial read watchdog 10 s, write watchdog 15 s per frame. These are separate from room approval. |
| Liveness | Check every 5 s. Recent traffic suppresses probes. Close on a check after more than 18 s of silence. |
| Playback | While playing, periodic anchors every 1 s or 8 s in power saving. Clock probes when needed every 2 s or 30 s respectively. Player events can trigger earlier updates. |
| Drift | In power saving, ignore absolute errors below 90 ms. At 90–120 ms during playback adjust speed for up to 4 s per correction. Seek above 120 ms. Paused corrections use seeks. |
| Progress | Save every 10 s while playing and on transition out of active playback. |
| Photos | Base64 split into 8,000-byte outgoing chunks; receiver still accepts legacy 40,000-byte chunks. A per-peer FIFO writer admits at most one waiting bulk chunk and 16 ordinary producers. Each chunk is followed by a session Ping; a matching Pong releases bulk admission without holding the common writer. Controls can run while waiting. This is a transport receipt, not durable delivery. There is no preemption of an in-flight frame. |

See [SyncEngine](../app/src/main/java/dev/trainchat/sync/SyncEngine.kt), [SyncCoordinator](../app/src/main/java/dev/trainchat/di/SyncCoordinator.kt) and [SwitchableTransport](../app/src/main/java/dev/trainchat/chat/SwitchableTransport.kt). These timings describe application policy. Measure latency and battery consumption separately.

## Evidence

[CI on d9cd33e](https://github.com/LastBan-D/TrainChat/actions/runs/53189175793) passed 1,943 JVM and 137 Python tests, lint, formatting, static analysis, all six coverage gates, APK checks and separate API 31 and 36 instrumentation jobs. The release build used a temporary CI key. This run did not establish a BLE session between two AVDs.

- [Two-emulator experiment](ble-emulators.md) covers the Android Bluetooth stack and virtual radio.
- [Physical-device checks](ble-checks.md) cover hardware, OEM background behavior and energy use.
- [Earlier evidence](reviews/) covers the builds named in each report. Keep historical transport results scoped to those builds.
