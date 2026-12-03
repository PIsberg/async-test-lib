# Java-WebSocket 1.6.0 and Xodus 2.0.1: no high or critical defect; a heavy agent cost on Xodus

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. Java-WebSocket 1.6.0, xodus-environment 2.0.1, read from Maven Central metadata 2026-12-03. Probes `java-websocket/` and `xodus/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a socket library that mixes frames hands one connection another's data, and a database that drops a committed write loses it for good.

## Java-WebSocket: every message intact, on its own connection

`WebSocketProbeTest` (8 x 60 = 480 bodies), a loopback server and three clients shared by all threads, text and binary messages up to large sizes, echoed back: 4800 sent, 4800 echoed, 0 damaged, 0 duplicated, 0 on another connection, no socket error. No detector report. One run.

## Xodus: no lost or torn transaction

`XodusProbeTest` (8 x 100 = 800 bodies, 4000 retried read-modify-write transactions): counter 4000, 4000 rows, the same after closing and reopening, 0 torn reads, nothing thrown. Two full runs. `AtomicityValidator` (PROMPT) reported `TransactionSet$MinMaxAwareSnapshotSet.min`, and `LockLeakDetector` (PROMPT) a `CriticalSection` "held for up to 13639ms". The longest transaction without the agent was 7 ms, so the hold is measured under the agent's slowdown; neither was triaged further.

## The cost of the run [async-test-lib, adds to #1729]

| Subject | transactions | time |
|---|---|---|
| `xodus/plain/TimedWrites.java`, no agent, 3 runs | 4000 | 399, 205, 172 ms |
| probe, `fields=true`, `detectAll`, 2 runs | 4000 | 200 s, 339 s |
| probe, `fields=true`, `detectAll`, 20 invocations | 800 | 31 s |
| probe, without `fields=true`, `detectAll`, 20 invocations | 800 | 5.8 s |
| probe, `fields=true`, `detectAll = false`, 20 invocations | 800 | 43 s |

The plain program and the probe are not the same harness, so read the first row as scale, not as a ratio. Thread dumps during a full run: the single `async-test-telemetry-drain` thread had used 141 s of CPU in 151 s elapsed, in `AtomicityValidator.recordFieldAccessUnderLocks` (one sample in `releaseConfinedOwnersLocked`, one in `noteGuard`), while the runner waited for the round. One earlier dump had Xodus's own timer thread in `TelemetryEventBuffer.publish` (compare #1658).

`xodus/src/test/java/com/example/DrainCostTest.java` (no Xodus, run one nested class at a time with `-Dtest=DrainCostTest$Shared50`) asked whether that cost grows faster than the work, 8 threads, 2000 short-lived objects per body, one run each:

| bodies | objects all thread-confined | plus one object per round shared |
|---|---|---|
| 400 | 24 s | 44 s |
| 800 | 42 s | 44 s |
| 1600 | 86 s | 131 s |

The confined column is linear. The shared one is too uneven to call, so no scaling claim is made and no new issue is filed; the Xodus numbers are added to #1729.

## What this says

No high or critical finding in either library.

## Not verified

- JDK 27 only, loopback only.
- Java-WebSocket not probed: close or reconnect while sending, TLS, fragmentation by hand, backpressure with a slow reader.
- Xodus not probed: entity store, crash recovery, background GC under load.
