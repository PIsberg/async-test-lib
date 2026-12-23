# SmallRye Fault Tolerance 7.1.1: two races in the standalone API (timeout interrupt, breaker notifications)

Build: `io.smallrye:smallrye-fault-tolerance-standalone` 7.1.1 (latest on Maven Central, lastUpdated 2026-11-10; no CDI container, `Guard` and `TypedGuard` programmatic API, default cached-pool executor), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/smallryeft](../probes/smallryeft). Agent: `includes=com.example;io.smallrye.faulttolerance`, alone and with `fields=true;collections=true` (profile `-Pfull`).

Picked for severity: the fault tolerance layer under Quarkus and WildFly services; a shared `Guard` is the documented usage, and a wrong exception type from a timeout, or a breaker whose state gauge is stale, misleads callers and operators.

## Result

Two defects, both reproduced agent-free on the shipped jar and removed by a patch that was run. Patched classes are in [probes/smallryeft/patch](../probes/smallryeft/patch) and are compiled into `target/patched` and `target/patchedcb`, which go first on the class path.

| # | Defect | Severity | Unpatched | Patched | Known upstream |
|---|---|---|---|---|---|
| 1 | `Timeout` interrupts the caller thread after a compare-and-set; a call that returns within a few hundred microseconds of the timeout gets `InterruptedException` (thrown at `FutureImpl.awaitBlocking:141`) instead of `TimeoutException` or its value. With `Retry` around it the timed-out attempt's retry keeps running on a pool thread after the caller was told it failed. | LOW to MEDIUM | no retry: 1 to 3 of 12,000 calls (6 runs); `Retry(2)`: 12 to 21 of 12,000 (5 runs); caller returned with its interrupt flag set in 2 of 12,000 once and in 1 of 3,200 once | 0 of 12,000 in 5 runs | no |
| 2 | `CircuitBreaker` fires `onStateChange` on the thread that won the CAS, after the CAS, so notifications can arrive out of order. An observer is told OPEN twice, or ends on OPEN while the breaker is HALF_OPEN. | LOW | 12,628 of 273,000 arrivals impossible for the state machine (4.6%); `delay=0`, quiet breaker: observer on OPEN, real state HALF_OPEN in 6 and 10 of 150 | 0 of 271,807 arrivals; 0 of 300 breakers | no |

Mechanism of 1: `Timeout.apply` stores `Thread.currentThread()` and a timer task runs `TimeoutExecution.timeoutAndInterrupt`: CAS RUNNING to TIMED_OUT, then `executingThread.interrupt()`, then completes the result. When the action returns between the CAS and the `interrupt()`, the caller's `Thread.interrupted()` check in the completion callback sees no flag, skips, and enters `FutureImpl.awaitBlocking`; the late interrupt wakes the barrier, the bare `catch (InterruptedException)` at line 123 swallows it, the result is not yet complete, and line 141 throws a new `InterruptedException`. If the interrupt arrives while the barrier is acquired, the flag stays set on return (the spec says it must be cleared). Patch: after `execution.hasTimedOut()` and on the executing thread, spin until the interrupt has been delivered, then run the existing `Thread.interrupted()`.

Mechanism of 2: `toOpen`, `toHalfOpen`, `toClosed` do `state.compareAndSet` then `ctx.fireEvent(TO_*)`. Thread A wins CLOSED to OPEN, the timer thread wins OPEN to HALF_OPEN and fires first, then A fires. The Javadoc says only "invoked upon each state change", so no ordering is promised, but both `Guard...onStateChange` and `CircuitBreakerMaintenance.onStateChange` are documented for observing state. Patch: CAS and `fireEvent` inside one `synchronized` block (a control, not a proposal: callbacks run under the lock).

Clean (ran, agent-free, 16 threads unless stated):

| Area | Setup | Result |
|---|---|---|
| Sync bulkhead | limit 4, 80,000 calls | max running 4 of 4; accepted 64,359 + rejected 15,641 = 80,000; `onAccepted`, `onRejected`, `onFinished` counts equal the outcomes |
| Async bulkhead | limit 4, queue 8, 4,800 calls, with and without synchronous queueing, with and without `cancel(true)` on 25% | max running 4 of 4; no hang; 12 of 12 calls accepted after the run |
| Rate limit | FIXED, ROLLING, SMOOTH, 50 per 200 ms, 16 threads for 2 s | permitted never above limit x windows (FIXED 500, SMOOTH 504 of bound 550) |
| Breaker | probe bound, 150 episodes x 4 settings, 16 threads released together | executions in half-open never above `successThreshold` (1, 2, 3); reopened after failing probes, closed after good ones 150 of 150 |
| Breaker | 8 threads for 3 s against a backend flipping every 100 ms | closed within 3 s of recovery in 2 of 2 runs |
| Async stack | retry 3 + timeout 6 ms + bulkhead 4+4 on `CompletionStage`, 4,800 calls, offloaded | no stuck future, only legal exceptions, 8 of 8 accepted after the run in 3 of 3 runs (one earlier run showed 1 to 2 of 8 rejected 500 ms after the load while the machine was busy; I could not reproduce it in 6 later runs and do not claim it) |

Read, not claimed: `Bulkhead.applySyncWithQueueing` (line 140) consumes an interrupt and returns `CancellationException`, which is the cancel path and is intended. `RateLimit` rejected calls consume permits (FIXED, ROLLING) and move the min-spacing clock (all three): a caller polling every 60 ms against `minSpacing` 100 ms is admitted 1 of 40 times. That is documented in `@RateLimit` and was closed as intended in smallrye-fault-tolerance#973. `StandaloneFaultTolerance` creates the timer thread without `setDaemon`; used from `main`, the JVM does not exit until `shutdown()` is called (verified: `ExitHang`, killed after 15 s, thread daemon=false). `shutdown()` is documented as required, so this is not claimed as a defect.

## Upstream search

`gh search issues --repo smallrye/smallrye-fault-tolerance` for interrupt, interrupted, InterruptedException, timeout, onStateChange, state change, callback, rolling, standalone, daemon: nothing describes either race. Related but different: #213 (CompletionStageTimeout cancel), #249 (open to half-open asynchronously), #557 (state change listeners, the feature), #233 (intermittent TCK failure, open since 2021, no detail). Not filed upstream.

Checked again on 2026-12-07 and not reported: an asserting copy of `TimeoutRaceTest`, agent off, saw 0 of 12,000 calls end in `InterruptedException`, so the defect was not reproduced through the test that day. See [the upstream reports list](../upstream-reports.md).

## async-test-lib

`TimeoutRaceTest` (8 workers, 1,500 rounds, `detectAll = true`, shared `Guard` with retry 2 and a 10 ms timeout) and `CircuitBreakerObserverTest` (8 workers, `detectAll = true`, shared breaker with `delay=0`, observer checks arrivals against the legal transition table).

| Agent | `TimeoutRaceTest` (12,000 calls) | `CircuitBreakerObserverTest` | Reported |
|---|---|---|---|
| off | 0 wrong exceptions, 39 s | 12,628 of 273,000 out of order, 36 s | `InterruptMonitor` and `InterruptSwallowingDetector` (FACT) on my own test catch, in the first version only |
| default | 0 wrong exceptions, 38 s | 225 of 306,679 out of order, 59 s | nothing |
| `fields=true;collections=true` | 1 `InterruptedException`, 62 s | 142 of 22,680 out of order (400 rounds, 22 s); 3,000 rounds hit the 250 s timeout | `InterruptMonitor` and `InterruptSwallowingDetector` (FACT) naming `FutureImpl.awaitBlocking:123` (the swallow site behind defect 1, reported whether or not the race fires); `ThreadLeakDetector` (VERDICT) and `DaemonThreadHygieneDetector` (VERDICT) on `SmallRye Fault Tolerance Timer 1` |

Neither race was reported as such under any configuration. The `DaemonThreadHygieneDetector` finding is correct (the thread inherits its creator's daemon flag); the `ThreadLeakDetector` one is the lazily started process-wide thread shape of #1963. Slowdown: at 3,000 rounds off 36 s, default 59 s, full agent over 250 s. Main was not run. Drafts: `drafts/smallryeft-issue-1.md` (late interrupt, P4), `drafts/smallryeft-issue-2.md` (out-of-order notifications, P4), `drafts/smallryeft-comment-on-1963.md`, `drafts/smallryeft-comment-on-1973.md`.

## Running it

```bash
cd async-findings/probes/smallryeft
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=8 -Dper=1500 -Djl=0 -Djh=200 -Dretries=0 -Dto=5 -cp "$CP" com.example.Scenarios spin   # defect 1, first InterruptedException prints its frames
java -Dthreads=8 -Dper=1500 -Djl=0 -Djh=200 -Dretries=2 -Dto=10 -cp "$CP" com.example.Scenarios spin  # defect 1 with Retry
java -cp "$CP" com.example.MaintDebug 8 150 0                                                         # defect 2
java -cp "$CP" com.example.Scenarios bulkhead | cb | rate | async | asyncv                            # clean areas
mvn -B test -Dtest=TimeoutRaceTest              # add -Dprobe.agent= for agent off, -Pfull for fields=true;collections=true
mvn -B test -Dtest=CircuitBreakerObserverTest
```

Patched controls: compile `patch/timeout` (Timeout, TimeoutExecution) or `patch/cb` (CircuitBreaker) against the class path with `javac -cp "$(cat target/cp.txt)" -d target/patched ...` and put the output directory first on `-cp`. For the `mvn test` control, copy the compiled classes into `target/classes` (which precedes the jars) and remove them afterwards.

## Not verified

- A `TypedGuard` over `CompletionStage` with the timeout race (only the synchronous path was raced), Mutiny and Kotlin async types, fallback under load, `@Asynchronous` CDI usage, a custom executor passed to `StandaloneFaultTolerance.configure` (a bounded one could starve timeouts), metrics adapters, Linux, async-test-lib main.
- Whether defect 1 needs the caller to be a pool thread to matter in practice; the repro uses plain threads.

## Upstream

Defect 2 (breaker notifications) reported upstream on 2026-12-07 as [smallrye/smallrye-fault-tolerance#1393](https://github.com/smallrye/smallrye-fault-tolerance/issues/1393) with an asserting `CircuitBreakerObserverTest`. Defect 1 (timeout interrupt) is still not reported. It had no asserting test that failed on every run; since 2026-12-18 `TimeoutEdgeInterruptTest` in [regressions/smallrye-fault-tolerance](../regressions/smallrye-fault-tolerance) is one, red on 7.1.1 and clean with `patch/timeout` (#2075). See [the upstream reports list](../upstream-reports.md).
