# Execution Flow

> Part of the [architecture documentation](../ARCHITECTURE.md).

How one `@AsyncTest` method actually runs, from JUnit's discovery of the template through to the
detector reports. This is the wiring; [detector-architecture.md](detector-architecture.md) covers
what the detectors themselves do, and [runtime-guarantees.md](runtime-guarantees.md) covers the
invariants the runner must not break.

## The chain

`@AsyncTest` is a JUnit 5 `@TestTemplate`. Six pieces carry an invocation:

1. **`AsyncTest` annotation** — declares `threads`, `invocations`, `timeoutMs`, the detector
   selection (`includes`, `excludes`, `preset`, `detectAll`; the per-detector flags were removed in
   1.13.0) and (since 1.6.0) `threadCounts` and `replaySeed`. A bare annotation runs
   `Preset.ESSENTIALS` (1.13.0); `detectAll = true` enables every detector, `preset = Preset.X`
   picks another curated bundle, `presets = {...}` adds several up (1.18.0), and `excludes` is what
   opts a detector out.

2. **`AsyncTestExtension`** — a `TestTemplateInvocationContextProvider` producing one invocation per
   `@AsyncTest` method, or one per `threadCounts[]` entry when that matrix is non-empty. Each
   invocation gets its own `AsyncTestInvocationInterceptor` carrying that entry's thread count.

3. **`AsyncTestInvocationInterceptor`** — converts the annotation into an immutable
   `AsyncTestConfig` snapshot via `AsyncTestConfig.from(ann, threadCount)` and calls
   `ConcurrencyRunner.execute(...)`. It calls `invocation.skip()` deliberately: the runner owns the
   full N×M execution, and restoring `proceed()` would run the body once outside the barrier,
   bypassing every detector.

4. **`ConcurrencyRunner`** — the orchestrator. A `CyclicBarrier` forces all threads to collide on
   the test body simultaneously, repeated for `invocations` rounds. It calls
   `LicenseGuard.check(config)` (cached per JVM since 1.6.0), sets up Phase 1 and Phase 2 detectors,
   draws each round's `replaySeed` from the run's `runSeed`, or pins it, collects failures from every thread, and calls
   `DetectorRegistry.analyzeAll()` afterwards. Per-worker `latch.countDown()` is guaranteed under
   every cleanup-failure path — see [runtime-guarantees.md](runtime-guarantees.md).

5. **`DetectorRegistry`** — instantiates only the enabled detectors (`null` otherwise) and runs
   `analyzeAll()` post-test to collect reports. There are two registries: the legacy
   `se.deversity.asynctest.DetectorRegistry` and the SPI-driven
   `se.deversity.asynctest.spi.DetectorRegistry`. Both coexist and run independently — see
   [detector-spi.md](detector-spi.md).

6. **`AsyncTestContext`** — a ThreadLocal holder giving test code access to the live detector
   instances through static accessors (`AsyncTestContext.falseSharingDetector()` and friends), plus
   `replaySeed()` for RNG-driven test bodies. Install and uninstall must always be symmetric; a leak
   propagates stale detector state into the next invocation and produces false positives or missed
   detections.

## Key supporting types

- **`AsyncTestConfig`** — immutable record of every annotation parameter, passed down the chain.
- **`DetectorType`** (`@AILocked`) — the enum addressing each pipeline detector, used in
  `excludes = {DetectorType.BUSY_WAITING}`. Adding a constant is a synchronized multi-place change;
  the module's `.claude/rules/` spell it out.
- **`Preset`** (1.6.0+): the curated bundles ([what each holds](../usage/configuration-options.md#presets)), resolved in
  `AsyncTestConfig.from` by deriving an effective `excludes` set.
- **`@BeforeEachInvocation` / `@AfterEachInvocation`** — hooks firing per invocation round, not once
  per `@AsyncTest` method.
- **`AsyncTestListener` / `AsyncTestListenerRegistry`** — the observability API; listeners must be
  thread-safe. `registerScoped(...)` (1.6.0+) gives try-with-resources scoping instead of JVM-wide
  registration. See [observability.md](observability.md).
- **`AsyncAssert`** — `awaitUntil`, `capture`, and `awaitAsync(stage, timeout)` (1.6.0+) for
  awaiting a `CompletionStage` inside a test body.
- **`BenchmarkRecorder`** — optional throughput-regression tracking; baselines land in
  `target/benchmark-data/`.
- **`Phase1DetectorSet`** — bundles the three Phase 1 detectors for a cleaner hand-off to
  `ConcurrencyRunner`.

## Invariants the runner must not break

`ConcurrencyRunner` is the most carefully calibrated code in the repo. Subtle changes to its timeout
logic or context lifecycle introduce flaky tests or silently disable detectors. Treat every edit as
high-risk and verify with the full suite.

**The interceptor skip.** `AsyncTestInvocationInterceptor` calls `invocation.skip()` intentionally.
Never "fix" it: the runner owns the full N×M execution, and `invocation.proceed()` would run the test
body once more outside the barrier, bypassing every detector.

**Rounds and the contention barrier.** Each of the `invocations` rounds submits the test body to N
workers that all block on a barrier so they hit the body at the same instant — that simultaneity is
the point, maximising interleaving coverage. Workers come from a platform pool or a
virtual-thread-per-task executor per config; `runner/SpinContentionBarrier` provides the spin
variant. Virtual-thread stress modes (`virtualThreadStressMode`) override the thread count with
preset stress levels.

**The timeout budget is converted exactly once.** `config.timeoutMs` becomes an effective budget
scaled by a CI multiplier via `resolveTimeoutMultiplier()`, and every downstream wait — per-round
remaining time, barrier awaits, completion waits — derives from that single value, never from
`config.timeoutMs` directly. That is what keeps the scaling from being applied twice. On exhaustion
the runner prints `DeadlockDetector.printRunThreadDump()` and throws a timeout error. That dump calls the run deadlocked only
for a cycle the detector would report for it; deadlocked threads an earlier test left behind are named apart (#2311).
For virtual workers, which `ThreadMXBean` never reports, it reads the JVM's JSON thread dump through `VirtualThreadLockGraph`, one
that `RunReporter.timeoutError` shares with the analysis after it; on a JDK whose dump names no locks (21 to 24) it says that a
deadlock among them cannot be ruled out, never that there is none (#2312). By then the workers' tasks are cancelled, and JDK 21's
executor forgets a cancelled worker (#1840), so there the stacks are only in the `runner.quiesce.stuck-worker` log lines.

**Context lifecycle.** `AsyncTestContext.install(...)` may only be called by `ConcurrencyRunner` —
nothing else installs contexts. `uninstall()` is idempotent (extra uninstalls are safe no-ops) and
the runner relies on that in its outermost `finally`. A leaked ThreadLocal propagates stale detector
state across invocations, causing false positives or missed detections. `@BeforeEachInvocation` /
`@AfterEachInvocation` hooks are discovered once per test and invoked around every round; a round's
after-hooks run even when its before-hook threw, which fails the round before any worker starts (#1477).

**Threads the body starts (#1253).** `install` also marks the worker in an inheritable
thread-local, `BodyThreadFailures`, so every thread a worker constructs belongs to the run, with or
without the agent; `uninstall` clears it. For the duration of `execute` the runner makes
`BodyThreadFailures` the JVM-wide default uncaught exception handler, installed immediately before
the try whose `finally` removes it, and counted, because test classes running in parallel overlap:
the last run out restores the handler the first one found, unless something replaced it meanwhile.
The handler hands a death to the dying thread's run and then to the default it found, or prints it
as `ThreadGroup` would, so it never swallows one. An `AssertionError` is queued on the context and
taken after each round's latch, failing that round, and once more after the last round, before
analysis; anything else feeds `UncaughtExceptionHandlerDetector`. With the agent, that last take
first joins the threads the run started through a woven `Thread.start` and left running, for at
most 100 ms in all, so one that fails just after the last round still fails the run (#1379); a run
whose body joins its threads, or starts none, waits for nothing. A run whose analysis has started
takes nothing. With the agent, a thread a worker starts through a woven `Thread.start` belongs to
its run through `agentContext()`, including one constructed under a run whose analysis has
started, and a pool thread killed by a task handed over through a woven
`execute` belongs to the run that handed the task over: the hand-off wrapper marks the pool thread
with that run and the throwable, matched by identity when the thread dies. Without the agent nothing
records the hand-off, so a pool thread kept in a static stays with the run whose worker built it,
and a later run's task that kills it is attributed to that earlier run and dropped. Guessing the
run in progress instead would blame a test running in parallel; attaching the agent, the default,
is the supported answer (#1378).

**Replay seeds.** Failures print a `replaySeed` that reproduces the failing round's randomness when
pasted into `@AsyncTest(replaySeed = N)`. The default `0` draws a fresh seed per round; a non-zero
seed fixes every round to that value. On its own the seed does not fix the thread schedule.

**Run seed.** The rounds' seeds are drawn in order from one run seed, `@AsyncTest(runSeed = N)` or, by
default, a fresh one. It repeats what a round seed cannot: a failure that needs state earlier rounds
left (#2108), and a check made after the run, where no round failed (#2106). The runner prints it
beside the round's seed when a run fails with completed rounds behind it, before the reports of a run
that timed out, and before the `failOn` gate when every round of a controlled run completed, each time
with the thread count and the run's total of escapes. It prints none of them when
the user pinned `runSeed` or `replaySeed`; `build()` refuses both together, so a failing run with a pinned
`runSeed` says to put `replaySeed` in its place.

**Controlled schedule.** With `controlledSchedule = true` the runner opens a
`telemetry.ControlledSchedule` per round, seeded with the round's replay seed, immediately before the
try whose finally closes it. Each worker joins it after the start barrier and leaves it in a finally
around the body, so only one worker runs at a time and the round changes hands only at a scheduling
point: `TelemetryRegistry`'s field-access hooks, every hook that replaces a substituted collection,
concurrency-utility, shared-instance or atomic call, and `AsyncTestContext.schedulePoint()`. Who runs next
is PCT's choice (random distinct priorities, `scheduleDepth` - 1 random priority drops per round, two
by default, #2111), so it depends on the seed and the depth alone. A worker that blocks or stalls without reaching a point is marked escaped by the
workers waiting for a turn, which keeps the round live and is counted in `runner.schedule.round`;
so is work of the run that starts on a thread the round does not control, as `outside=` (#2297). Only a
round with neither replays exactly, and the failure line says which it was. Controlled
rounds run on platform workers: on JDK 21 a virtual worker parked by the schedule inside
`synchronized` pins its carrier, and enough of them leave the next worker nowhere to run.

**Perturbation.** With `perturb = true` the runner opens a `telemetry.Perturbation` per round
beside where a controlled schedule would open, seeded with the round's replay seed, and closes it in
the same finally; `build()` refuses both together. Each worker draws up to 3 window indices after
the start barrier and records how many windows it met in a finally around the body, in one per-slot
record for the run. A window is a write that `TelemetryRegistry`'s field-access hooks see after the
same worker read that field of that object (tracked in an 8-entry ring per body), a map hook's key
write after the same worker's read of that key in that map (`Perturbation.key`, from
`AgentCollectionHooks`, #2072; `replace` and `Properties.setProperty` are such writes too, #2095), or `AsyncTestContext.schedulePoint()`. One worker pauses at a time, and a pause ends once every other
worker has left its body, counted by leaving rather than by being inside, since a worker still
waking from the barrier has not entered yet (#2042). A thread a worker starts, through a woven
`Thread.start` (`AgentThreadHooks.forkAndAttribute`), is adopted: it joins the round at its first
window, and drops its pauses at its next window once the round has closed, so a pool thread that
outlives the round never pauses in a later one. A task a worker submits through a woven executor
call carries the round in its `HandedTask` and swaps pauses of its own in around its run. Each
takes the next slot after the workers and draws over what one of the last adopting round's adoptees
met (up to 8 counts kept after the worker slots of the record, with how many that round adopted),
since the workers that hand the work on may meet none; its pause ends once every worker has left.
Adopted threads and tasks share a budget of 3 pauses per worker per round, charged when a pause is
taken, and when the last round adopted more than that, each adoption is admitted to one pause with
the chance that spreads the budget over all of them (#2073). A map key is matched by its
`hashCode()` only when it is a `String`, a boxed primitive or a `UUID` (and the map is no
`IdentityHashMap`); any other key by identity, so the hook never runs the program's own code.

**Interrupt injection.** With `injectInterrupts = true` the runner keeps a `runner.InterruptInjection`
for the run and opens one per round beside the perturbation, closing it in the same finally. The
round's seed picks the target slot and a delay within that slot's last body duration. Opening the
round, inside the try whose finally closes it, starts a daemon injector thread before the workers
are released, which polls every 50 µs until the target publishes when its body started: started on
the target, it made the target reach its body about 100 µs after its peers, so a body that hands out
roles by arrival always gave the target the same one (#2092). From then the injector interrupts the worker the first time it is `WAITING` or `TIMED_WAITING` with a first non-JDK frame outside the
runner, `telemetry` and `AsyncTestContext`. An ARMED, FIRING, DELIVERED, DONE state machine
makes sure no interrupt lands after the body: the worker claims DONE before anything else in its
cleanup, or waits while the interrupt is FIRING; a DONE it finds there is a round that timed out and
closed the injection, and counts as no interrupt. It then judges the body, clears the flag, and joins the injector.
A body that threw after the interrupt breaks the rendezvous for its peers; a peer that meeting had already released still passes, since `awaitRendezvous` reads the phase the break found and accepts one past its own. An interrupt that lands as a meeting completes is read the same way: `Phaser` checks the phase before the interrupt flag, so the wait can throw for a meeting that happened, and the worker then returns with the flag set instead of failing the round as cancelled (#2204). After the last round a
run that delivered no interrupt fails (#2041). After closing each round's injection the runner logs
`runner.interrupt` at DEBUG with the target slot, whether the interrupt landed and the wait it
reached, and `runner.config` says `interrupts=injected` (#2079).

Each round also hands `AsyncTestContext.interruptingTasks` a function the agent's `HandedTask` calls on
the pool thread as a value-returning task (`call` or `get`, never `run`) a worker handed over
starts (#2077); while the round is ARMED, and unless the task runs inline on its worker, it registers
the task and returns the callback its `finally` calls first, with what the task threw. The injector
looks at those tasks for the target worker's: odd rounds after the worker, even rounds before it, and
only at them once the run has handed any over, because the worker waiting on the task's future is
already waiting before the task reaches its own wait. The injector interrupts a task only under
the task's lock while it has not ended, so a pool thread that has moved on to its next task is never
interrupted. The worker's own judgement passes a body exception when the interrupt went to its task.
The task's callback waits out FIRING, clears the flag (ForkJoinPool on JDK 21 keeps it for the next
task) and records a loss when the task returned normally with the flag cleared; the runner takes it
after closing each round and once more after the last, so a task that ends before then fails the run,
while one still running at that point is not judged. A thread the body starts is not interrupted:
nothing it returns says whether it passed the interrupt on.

**Uninstrumented rounds.** `execute` makes its rounds in one or two passes (`runner.UninstrumentedRounds`, #2334), each with
an executor, an `AsyncTestContext` and a time budget of its own. The first is the run as described here. With
`uninstrumentedRounds = N` a second follows once the first has passed the `failOn` gate. The agent takes its code out
for it through the switch it handed to `telemetry.WovenCode` when it installed, and puts it back in a `finally`
([weaving.md](../agent/weaving.md#taking-the-code-out-and-putting-it-back)). The detectors exist in the second pass, because the body may call one,
but their analysis answers nothing: without the agent they miss the locks and hand-offs it reports. The controlled
schedule, interrupt injection, the benchmark and the JFR feed are off in it. The classes are shared by the whole JVM,
so every run holds `UninstrumentedRounds.CODE_IN_USE` for reading during its first pass and the second takes it for writing, waiting up to
`timeoutMs`; the lock is fair, so new runs queue behind a waiting second pass. A run started on the thread of another
one takes neither, since it would wait for itself.

**Failure paths.** On failure the runner prints the replay seed, fires listeners, prints reports and
rethrows; timeout-like assertion errors are rerouted through the timeout error with diagnostics. The
`failOn` gate runs only on the success path — see
[configuration-resolution.md](configuration-resolution.md).

**Failed assumptions.** A round whose every failure is a `TestAbortedException`, from a JUnit
`Assumptions.assume*` call in the body or in a `@BeforeEachInvocation` or `@AfterEachInvocation`
hook, ends the run with that exception, unwrapped, so JUnit reports the test as aborted (skipped), as
for a `@Test` (#1578). Nothing failed, so no replay seed is printed and no listener hears
`onTestFailed`; what earlier rounds found is still printed, report-only. A round that mixes an
abort with any other failure stays a failure. `AsyncTestRunner.run` throws the same abort.
