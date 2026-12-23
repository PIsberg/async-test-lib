# Apache DataSketches 9.1.0: `compact()` on a shared concurrent theta sketch throws while it is written; Druid 1.2.28 and gRPC-java 1.86.0 clean

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central (released 2026-12-01; the request said "1.5.0", read as 1.15.0, the version on Central today). JDK 27.0.1.1, Maven 3.10.1. Earlier iterations used 1.14.4 or an unreleased main.

## DataSketches: confirmed defect

**Verdict:** confirmed defect (**[P2]**: a documented read operation of the concurrent sketch throws `ArrayIndexOutOfBoundsException` under ordinary use). `ConcurrentSharedThetaSketch` declares `compact()`, and its class comment says the shared sketch "can serve queries at any time". Calling `compact()` while threads update their local buffers threw in 163 of 300 calls under `@AsyncTest` (6 threads, 100 invocations) and, with no agent and no async-test-lib, in 50, 41 and 23 of 4000 calls in 3 of 3 plain-JUnit runs. No detector named it: it was found by the invariant, as with Commons JCS and Quartz. The shared-sketch `getEstimate()`, `getRetainedEntries()` and `getUpperBound(2)` never threw (40000 calls each, 0 failures), and `compact()` after the writers finished and propagation drained passed 1000 of 1000. Reported upstream on 2026-12-07 (see Upstream below); before that I did not find an existing issue: `gh search issues --repo apache/datasketches-java "compact concurrent"` printed nothing.

### How @AsyncTest was used

Probes in `async-findings/probes/datasketches/` and, agent-free, `datasketches-plain/`.

- `ThetaConcurrentProbeTest`: one shared sketch (`UpdatableThetaSketch.builder().setNominalEntries(1 << 15).buildShared()`), a thread-local `buildLocal(shared)` per thread, 8 distinct keys per body, 600 bodies. The total stays under the nominal entries, so the estimate must equal the keys fed. **Passed: fed 4800, estimate 4800.0.** No detector output at all.
- `ThetaReadWhileWriteProbeTest`: the same writes, and every second body also calls `shared.compact()` and `shared.getEstimate()`. **Failed: 163 reads threw.** Overshoot (a compact estimate above the keys fed) was 0.
- `ThetaCompactPlainTest` (plain JUnit, raw threads, `-Dlicense.mock.mode=true` only, no `-javaagent`): 4 writer threads x 4000 updates, 2 reader threads x 2000 `compact()` calls. 3 of 3 runs failed.
- `ThetaQueryPlainTest`: bounds the claim. `getEstimate` and friends while writing: 0 thrown. `compact()` after writers: 1000 ok, estimate 16000.0.

### Output

```
PROBE errors=163 overshoot=0 fed=4800 estimate=4800.0
PLAIN reads_ok=3950 thrown=50 first=java.lang.ArrayIndexOutOfBoundsException: Index 1895 out of bounds for length 1895
PLAIN   at org.apache.datasketches.theta.CompactOperations.compactCache(CompactOperations.java:298)
PLAIN   at org.apache.datasketches.theta.CompactOperations.componentsToCompact(CompactOperations.java:80)
PLAIN   at org.apache.datasketches.theta.UpdatableThetaSketch.compact(UpdatableThetaSketch.java:161)
PLAIN   at org.apache.datasketches.theta.ThetaSketch.compact(ThetaSketch.java:167)
```

Runs 2 and 3: `thrown=41` (Index 1314 of 1314) and `thrown=23` (Index 768 of 768). The index always equals the array length, which is the signature of a count read too early.

### Analysis

Read from the 9.1.0 sources jar, not instrumented. `UpdatableThetaSketch.compact(dstOrdered, dstSeg)` (line 161) calls `componentsToCompact(getThetaLong(), getRetainedEntries(true), ...)`. Those arguments are evaluated first, so the entry count is a snapshot. `CompactOperations.compactCache` (line 298) then allocates `new long[curCount]` and scans the whole live hash table with `cacheOut[j++] = v`. `ConcurrentHeapQuickSelectSketch` does not override `compact` and takes no lock for it, while its background propagation thread keeps inserting hashes into that table. If the table gains an entry after the count was read, the scan finds more than `curCount` values and `j` runs off the end. (If a rebuild lowers theta mid-scan the other way, the same code throws `SketchesStateException: Possible Corruption`; I did not see that in these runs.) I did not instrument the sketch to catch the interleaving, so the cause is the reading of the code plus the plain-JUnit result, not a captured trace.

Why it matters: `compact()` is how a concurrent sketch is serialized or handed to a `Union`. A service that snapshots its shared sketch on a timer while ingesting gets an exception at an arbitrary moment.

### Fix

**Not verified.** Directions: make `ConcurrentHeapQuickSelectSketch.compact` take the same mutual exclusion with propagation that `reset()` and `rebuild()` already use, or build the compact form from the `volatileEstimate_`/snapshot state the class already keeps for queries, or document that `compact()` needs a quiesced sketch. I did not patch the library.

**Workaround (verified only in the sense that the quiescent case passes):** call `compact()` only after the writers have stopped and propagation has drained.

### Draft upstream issue (superseded on 2026-12-07 by the filed issue, which has a verified candidate fix; see Upstream below)

> `ConcurrentSharedThetaSketch.compact()` throws `ArrayIndexOutOfBoundsException` while local sketches are updating. 9.1.0, JDK 27. `buildShared()`, 4 threads each with `buildLocal(shared)` calling `update`, 2 threads calling `shared.compact()` in a loop: 23 to 50 of 4000 calls throw at `CompactOperations.compactCache(CompactOperations.java:298)`. `getEstimate()` does not. Repro: `async-findings/probes/datasketches-plain/`.

## Alibaba Druid 1.2.28 (pool of 4 over H2 2.5.252): clean

Probes `druid/DruidPoolProbeTest` and `druid/DruidEvictorProbeTest`, agent `includes=com.example;com.alibaba.druid`.

- Borrow, `SELECT SESSION_ID()`, return, 6 threads x 200 bodies: no physical connection leased twice, at most 4 leased, at most 4 sessions at the end, pool `getActiveCount()` back to 0. Passed (1 test, 0 failures).
- Evictor racing the borrowers (`timeBetweenEvictionRunsMillis=1`, `minEvictableIdleTimeMillis=1`, `testWhileIdle`, `validationQuery`): nothing threw, every `SELECT 41 + 1` returned 42, max leased 4, active 0 and pooling 0 at the end. Passed.
- Detector output: AtomicityValidator (PROMPT) on `DruidConnectionHolder.useCount`, which is a pool hand-off (the holder passes between threads through the pool's lock), the same class as report 21. Not verified beyond that reading. InterruptMonitor and InterruptSwallowingDetector (PROMPT, severity HIGH) on `DruidDataSource.shrink:3077`, which runs on Druid's own destroy thread (`Druid-ConnectionPool-Destroy-...`), where an interrupt is that thread's stop signal. Not a defect on the caller's thread; the same recurring pattern as Netty `waitForNextTick` and OkHttp `TaskRunner`.

## gRPC-java 1.86.0 (in-process channel and server): clean, one async-test-lib false positive

Probes `grpc/GrpcInProcessProbeTest` and `grpc/GrpcIdleProbeTest`. A generic unary method with a string marshaller (no protobuf), one shared `ManagedChannel`, `ClientCalls.blockingUnaryCall` from 6 threads.

- 6 x 100 calls: every caller got its own echo, the server handled exactly what the clients sent, channel and server terminated. Passed.
- Same calls while every third body calls `channel.enterIdle()`: sent 600, handled 600, errors 0. Passed.
- **Detector false positive, reproduced: SharedCollectionDetector (PROMPT) reports `ClientCalls$ThreadlessExecutor` as "write operations from 2 threads ... DATA CORRUPTION RISK".** That class is `extends ConcurrentLinkedQueue<Runnable>` (grpc-stub 1.86.0 `ClientCalls.java:794`). Control E30 is a user class of that shape and fires; E31, the same queue as a field, is silent when run alone. Filed as #1685 ([P3]). Probes `controls-1150/`.
- Not investigated: AtomicityValidator on `Rescheduler.enabled`/`runAtNanos` and `DelayedClientCall.startHeaders` (gRPC confines these to a `SynchronizationContext`, a serializing executor, which would make them a confinement false positive; I built no control), ThreadLocalMonitor on a ThreadLocal read by `grpc-default-executor` threads, and one SharedCollectionDetector report on an `ArrayDeque` I did not trace.

## Not verified

- No library source was patched, so no fix is claimed for DataSketches.
- Only JDK 27 and only these versions were run. Each probe ran once under the agent, except the plain DataSketches test (3 runs).
- The DataSketches mechanism is read from source and consistent with the index equalling the array length; no trace of the interleaving was captured.

## Upstream

Reported upstream on 2026-12-07 as [apache/datasketches-java#830](https://github.com/apache/datasketches-java/issues/830), see [the upstream reports list](../upstream-reports.md).
