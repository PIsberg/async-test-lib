# Netty 4.2.21 `HashedWheelTimer`: the first `newTimeout()` clears the caller's interrupt flag

**Verdict:** confirmed defect (**[P3]**, low severity, deterministic: first `newTimeout()` / `start()` unconditionally clears caller's interrupt flag). A thread whose interrupt flag is set and that schedules the first task on a fresh `HashedWheelTimer` returns from `newTimeout()` with the flag cleared, **in 50 of 50 attempts in each of 3 runs, without the agent**. The detectors named the exact catch block. A three-line fix passes 3 of 3 runs. This is the third swallowed-interrupt defect in this hunt, after HdrHistogram ([05](05-hdrhistogram.md)) and Eclipse Collections ([12](12-eclipse-collections.md)). Reported upstream on 2026-12-07 (see Upstream below).

## How @AsyncTest was used

Probe: `async-findings/probes/netty-common/`, class `NettyWheelTimerProbeTest`.

- `new HashedWheelTimer(1, MILLISECONDS, 64)` per test. Body: `newTimeout(task, 0-2 ms)`, and for half the tasks an immediate `cancel()`. Each task records its id when it runs.
- `@AfterEach` (after 300 ms and `stop()`): no task ran twice, no task ran after `cancel()` returned true, and scheduled = ran + cancelled + unprocessed.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;io.netty.util`, async-test-lib from main `5118acadf`.

The timer invariants all held. The run took 150 s, against 3 s for the Recycler probe in the same JVM. The likely cause is a 1 ms worker tick under the full weave. Not investigated.

## Output

```
[AsyncTest] InterruptMonitor trust=FACT
Ignored interrupts:
  - InterruptedException caught at io.netty.util.HashedWheelTimer.start:372 is neither rethrown nor restored, and its method ran during the run
  - InterruptedException caught at io.netty.util.HashedWheelTimer$Worker.waitForNextTick:613 is neither rethrown nor restored, and its method ran during the run
[AsyncTest] InterruptSwallowingDetector trust=FACT
  - The catch of InterruptedException at [io.netty.util.HashedWheelTimer.start:372] neither rethrows it nor restores the
    interrupt flag, and its method ran on thread 'async-test-worker-1804' during the run
```

The plain repro without the agent (`probes/netty-noagent/WheelTimerStartInterruptReproTest`) creates a fresh timer, sets the calling thread's interrupt flag, calls `newTimeout(t -> {}, 10 ms)` and checks the flag, 50 times:

```
attempts (of 50) where newTimeout() cleared the caller's interrupt flag ==> expected: <0> but was: <50>
```

The same in all 3 runs.

## Analysis

`HashedWheelTimer.start()` (4.2.21.Final sources, around line 365), called from `newTimeout()` on first use:

```java
// Wait until the startTime is initialized by the worker.
while (startTime == 0) {
    try {
        startTimeInitialized.await();
    } catch (InterruptedException ignore) {
        // Ignore - it will be ready very soon.
    }
}
```

With the flag already set, `CountDownLatch.await()` throws at once and clears it. The catch ignores the exception and the loop waits again. Waiting on is a reasonable choice, since the worker really is about to start. Dropping the flag is the defect. A request handler that was asked to stop (for example by `Future.cancel(true)` or an executor shutdown) and schedules its first timeout on a lazily started timer loses that request.

The other site, `Worker.waitForNextTick:613`, runs on the timer's own worker thread. There an interrupt is the shutdown signal: the catch checks `WORKER_STATE_SHUTDOWN` and returns. That is a deliberate use of the interrupt, not a defect.

## Fix

**Candidate, verified:**

```java
boolean interrupted = false;
while (startTime == 0) {
    try {
        startTimeInitialized.await();
    } catch (InterruptedException ignore) {
        interrupted = true;
    }
}
if (interrupted) {
    Thread.currentThread().interrupt();
}
```

- Verified with a shadowing `io.netty.util.HashedWheelTimer` in `probes/netty-fix-noagent/`: 3 of 3 passes, 0 of 50 attempts losing the flag. The originals failed 3 of 3 with 50 of 50. The netty-common jar is not signed, so the shadow in `target/test-classes` is the class that ran.

## The rest of this iteration

- **Netty `Recycler`** (`NettyRecyclerProbeTest`): 1800 bodies of get, recycle on the same thread or hand off to another thread, recycle there. No object was ever held by two holders at once. Clean, with no detector output.
- **Netty `HashedWheelTimer` (other)**: DaemonThreadHygieneDetector (VERDICT) flagged the timer's worker `pool-2-thread-1` as non-daemon and alive at analysis. The probe stops the timer in `@AfterEach`, which runs after analysis, and the default thread factory makes non-daemon threads by design. That fits the earlier report that thread checks run before `@AfterEach` (#1576 territory). Not a Netty defect.
- **Kryo 5.7.1 `Pool`** (thread-safe, max 4): no instance obtained twice at once, at most 4 free, all round trips correct. AtomicityValidator (PROMPT) on `Pool.peak`, a statistics field, not investigated. Clean.
- **Prometheus simpleclient 0.16.0** (the legacy client), the same `inc()`/`clear()` race as in [17](17-prometheus-client.md): passed, with no exception and no lost increment. Its `clear()` rebuilds `noLabelsChild` straight away, and `inc()` reads the field once, so the 1.x defect is not in the legacy client. AtomicityValidator still flags `SimpleCollector.noLabelsChild` (PROMPT).

## Upstream

Reported upstream on 2026-12-07 as [netty/netty#18712](https://github.com/netty/netty/issues/18712), see [the upstream reports list](../upstream-reports.md).
