# Apache Ratis 3.3.1: a replicated counter held through leader restarts

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. ratis-server, ratis-client, ratis-grpc, ratis-common and ratis-metrics-default 3.3.1, read from Maven Central metadata 2026-12-03. Probe `ratis/`, agent `fields=true;collections=true`, `includes=com.example;org.apache.ratis`, license mock mode.

Picked for severity: Ratis is the Raft implementation under Apache Ozone and IoTDB; a lost or doubled write in it would be critical.

## Ratis: held

Three peers over gRPC on localhost in one JVM, each with its own storage directory, and a state machine that adds one per applied entry and replies with the new value (`ratis/src/main/java/com/example/`).

`Failover` (no async-test-lib): 8 clients increment and then read, while the leader is closed and started again from its storage every few seconds. Runs with leader stops lasted 40 seconds, the control 20.

| Setup | Runs | Leader stops | Acknowledged increments per run | Lost, applied twice, or duplicate reply | Reads older than a value acknowledged before them |
|---|---|---|---|---|---|
| steady (control), linearizable reads | 1 | 0 | 15094 | 0 | 0 |
| leader stops, linearizable reads | 7 | 45 | 18891 to 28350 | 0 | 0 |
| leader stops, default read option | 2 | 13 | 50592, 51898 | 0 | 0 (not promised by this option) |

No write or read failed after the client's retries. In 4 of the 9 runs with leader stops one replica was still behind 5 seconds after the clients stopped; in the 2 of those that were checked again, all three were equal at 25 seconds.

`ClusterProbeTest` (8 threads, 25 rounds, 3 increments and reads per body, 3 leader stops), 2 runs: 600 increments acknowledged, final value 600, no duplicate reply, no old read. A first sizing (50 rounds, 5 per body) ran out of its 120 s budget after 27 rounds; its final-value check is not meaningful because abandoned bodies had writes in flight, and it is not counted.

## async-test-lib

No new defect. Reports from the passing probe, none naming a failure that was observed:

- `CompletableFutureCompletionLeakDetector` (VERDICT), 1201 pending futures: `RaftClientImpl.PendingClientRequest` holds a `replyFuture` that the blocking client never completes or waits on (read in ratis-client 3.3.1). This is the shape of [#1735](https://github.com/PIsberg/async-test-lib/issues/1735), fixed on main after 1.15.0 by reporting a pending future only when something waits for it; main was not run here.
- `ThreadLeakDetector` (VERDICT): three `JvmPauseMonitor` threads alive at analysis. The probe restarts peers inside the run and closes the cluster in `@AfterAll`, so they were running on purpose.
- `AtomicityValidator`, `AtomicNonAtomicUpdateDetector`, `SharedCollectionDetector`, `ExecutorShutdownDetector`, `ThreadLocalMonitor` (PROMPT): not examined.

## Not verified

- One JVM on one machine: no network partitions, message loss, disk faults or process kills (a stopped peer was closed cleanly).
- Snapshots, log compaction, membership changes and leader transfer were not used.
- Netty transport.
