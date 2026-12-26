# Test Hygiene Audit 12/13/2026
The goal is to separate the tests that need real I/O and move the rest to a common `TestCoroutineScheduler`, managed dispatchers, and
waiting for observable events.
## Socket tests (real time by nature)
| Test | Reason |
|---|---|
| `connect/ConnectionManagerTest` | real TCP sockets on loopback, `Dispatchers.Default`, polling `delay(20)` |
| `connect/MultiUserIntegrationTest` | real TCP sockets, `System.currentTimeMillis()` |
| `net/TcpServerTest` | `java.net.Socket` and real bind |
These tests remain in real time; the general virtual scheduler
does not apply to them.
## Without sockets, but on real dispatchers
| Test | What is used | What interferes with virtual time |
|---|---|---|
| `chat/ChatRepositoryTest` (16 tests after the baseline) | `Dispatchers.setMain(Default)`, real `CoroutineScope(Default)`, poll `delay(10/20)`, `withTimeout(5–10 s)` | `MessageStore.load/save` synchronous; two tests block it with `CountDownLatch` |
| `data/HistoryRecoveryTest` (6) | same template, `CountDownLatch`, real IO | intentionally checks write order and cancellation on blocking writer |
| `data/RoomHistoryRepositoryTest` (2) | `runBlocking`, `withTimeout` | real files and IO actor |
| `media/RemoteControlGuardTest` | `Thread.sleep(900)` | checking the suppression window using the system clock |
| `ui/util/FormattersTest` | `System.currentTimeMillis()` | relative time |
## Migration order
1. Bring out a general helper: one `TestCoroutineScheduler` per test, `Main`
through `StandardTestDispatcher(testScheduler)`, `storageDispatcher` -
test where there is no blocking I/O.
2. In `ChatRepositoryTest`, replace polls of the form
`while (...) delay(20)` with `repository.messages.first { ... }` and
`repository.unread.first { ... }`; limitation - `withTimeout` only
as the limit of external I/O.
3. Leave two tests with `CountDownLatch` inside `load` on the real IO,
, marking them separately: the blocking store is the test seam.
4. In `HistoryRecoveryTest`, leave real IO for
write cancellation scenarios; transfer the remaining checks to the virtual scheduler.
5. After each step - a profile launch, then the entire unit set;
`ConnectionManagerTest` and `MultiUserIntegrationTest` launch separately.
## Completed 12/13/2026
Added `app/src/test/java/dev/trainchat/test/TestDispatchers.kt`:
`installMainDispatcher()` creates `StandardTestDispatcher(testScheduler)` and
puts it on `Dispatchers.Main`, so Main, `storageDispatcher` and
`backgroundScope` work on one virtual scheduler.
- `ChatRepositoryTest`: 12 tests transferred from `runBlocking` +
`Dispatchers.Default` to `runTest`; polls `while (...) delay(10/20)`
replaced by `runCurrent()` and `advanceTimeBy()`.
- `HistoryRecoveryTest`: `checkFailedSwitch` (both write and
encryption error tests) moved to `runTest`; real IO is saved for the write cancel and clear scenarios
.
- Three tests
`ChatRepositoryTest` (blocking `load`/`save`, slicing gate) and five
tests `HistoryRecoveryTest` (blocking writer/clear). These are test seams,
and not external application I/O.
- Socket tests from the top table have not been changed.
Check: `:app:testDebugUnitTest` - 417 tests, 0 failures/errors/skipped;
`:app:ktlintCheck` and `:app:detekt` green. Separate observation: single
`advanceUntilIdle()` did not run the `requestFlush` task in `backgroundScope`,
, therefore `runCurrent()` is used in the `close flushes last message...` test.
