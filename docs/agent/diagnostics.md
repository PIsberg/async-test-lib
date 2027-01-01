# Agent diagnostics and troubleshooting

Part of the [Agent Instrumentation Guide](../AGENT.md).

## 6. Diagnostics

The agent installs a `DiagnosticListener` (a Byte Buddy `AgentBuilder.Listener`) so that
weaving outcomes — which Byte Buddy otherwise swallows silently — are visible.

**Default (no `debug`): errors only, one line each.** For every type the agent fails to
weave, it prints a single line to `System.err`:

```
[ASYNC-TEST-AGENT] Failed to instrument com.myapp.Foo: java.lang.IllegalStateException: ...
```

Only the throwable's `toString()` is printed — no stack trace — to keep CI logs clean. If you
see this line, that class was **not** instrumented; the message tail tells you why.

**With `debug=true`: verbose.** Additionally logs one line per **successfully** instrumented
type, and appends a full stack trace after each error line:

```
[ASYNC-TEST-AGENT] Instrumented com.myapp.OrderService
[ASYNC-TEST-AGENT] Instrumented com.myapp.Cart
[ASYNC-TEST-AGENT] Failed to instrument com.myapp.Weird: ...
    <full stack trace>
```

Use `debug=true` when a class you expected to see events from is not producing any: the
`Instrumented` lines confirm what was actually woven, and a `Failed to instrument` line points
at the cause.

---

### When the runner says a detector cannot see

A detector that is switched on but has nothing feeding it produces an empty report, and an empty
report looks exactly like a clean bill of health. The runner refuses to let those two read the
same, so it announces each case once per JVM at INFO. Once per JVM, not once per test: a suite of
a thousand `@AsyncTest` methods must not drown in it, and the user this affects is precisely the
one who does not have DEBUG enabled.

| Event | What it means | What to do |
|---|---|---|
| `runner.selection.partial` | The run's selection left detectors out (`detectors=` of `of=`, and `selection=` as in `runner.config`); a bare `@AsyncTest` runs `ESSENTIALS` since 1.13.0 (#956). Not a finding, and not a defect. | Nothing, if the selection is what you meant. `-Dasync-test.detectAll=true` runs every detector for one build. |
| `runner.agent.absent` | `AtomicityValidator` is enabled and the agent's telemetry pipeline is not running, so nothing auto-records field accesses. | Start the test JVM with `-javaagent:` as the README quick start does ([attaching](attaching.md)); with only the artifact on the test classpath the runner loads it at runtime as a fallback. Or record through `AsyncTestContext` explicitly. If the artifact is there, check for `-Dasynctest.agent=off`, a test in the default package, or a `runner.agent.attach.failed` line, which is what a JVM that refuses runtime loading produces. |
| `runner.detector.inert detector=DaemonThreadHygieneDetector` | The runner's workers are daemon threads in both thread modes (#479), and a thread inherits the daemon flag of its creator, so every thread the body constructs is already daemon and the detector's rule has nothing to judge. | Record a thread whose factory sets the flag itself, such as anything from `Executors.defaultThreadFactory()` or a JDK thread pool, or a thread created outside the body. `useVirtualThreads = false` does not change it. |
| `runner.detector.inert detector=DeadlockDetector` | `findDeadlockedThreads()` reports platform threads, and this JVM's thread dump does not name monitors either, so a cycle between the virtual workers cannot be seen here. | `useVirtualThreads = false`, or a JDK whose thread dump carries monitor ownership. |
| `runner.detector.dormant detector=… type=…` | The test names the detector in `includes`, and nothing in the run could feed it: it hears only what a test records and nothing asked for it, or the agent feeds it and is not attached (#2335). Said for a detector named in `includes` only, once per JVM for each. | Record through `AsyncTestContext.detector(X.class)`, or start the test JVM with `-javaagent:` and `fields=true,collections=true`. With the agent attached nothing is said, even if it saw no such call. |

Read a clean report from any of these as "not observed" rather than "nothing there". Each event
names the test that triggered it, and each carries a `hint=` field with the same advice as the
table above.

Rounds a test asked for with `uninstrumentedRounds` and did not get log `runner.uninstrumented.skipped` at WARN, for each such
run (#2334). `reason=` says whether other runs were still in progress after `timeoutMs`, or the attached agent cannot
take its code out of loaded classes: one older than 1.17.0, or a JVM that cannot retransform. The test then ran its
other rounds only.

A run with no findings, with the agent attached with `fields=true`, prints one line to stderr, once per JVM, saying that
the woven code is slower and can keep a race from happening that the test's own assertions would catch. It names
[`uninstrumentedRounds`](../usage/results-and-practices.md#when-the-agent-hides-the-race) and `controlledSchedule`, and is left out for a run that uses
one of them.

An agent attached by hand with `fields=true` and no `includes=` weaves every class it may, the libraries around the test too.
Once at least 200 woven classes are outside the first three segments of the test's package, the end of a run prints one line to
stderr, once per JVM (#2352): how many there are, the package that has most of them, and the `includes=` that leaves them alone.
Narrowing is a trade: the run gets faster, and a race inside a library is no longer reported. Nothing is printed for a test in the
default package.

A run with no findings, with the agent attached without `fields=true` or `collections=true`,
prints one line to stderr, once per JVM, naming the option that was off and what it would have
analysed (#2045): `[AsyncTest] No findings, but the agent ran without fields=true (plain field reads
and writes outside getters and setters) and collections=true (...); those were not analysed.` In eight
libraries of the async-findings hunt the default mode's silence was read as "nothing there" while
those options named a defect at FACT. It goes to stderr, beside the reports, so a no-op logger does
not hide it.

The first reports printed in full are followed by one line, once per JVM, saying how the agent was
attached (#2047): `[AsyncTest] The agent made the reports above with the arguments
fields=true,includes=com.acme ; to see them again, attach it with -javaagent:<async-test-agent
jar>=fields=true,includes=com.acme .` The options decide what can be reported, so this is what to pass to
see a finding from a CI log again. When the runner attached the agent itself, they are the ones it chose.
Without an agent nothing is printed.

A run after which an `includes=` entry has still woven no class prints one stderr line naming it,
once per entry per JVM (#2044): `[AsyncTest] After <test> the agent has woven no class under
includes=<entry>, so nothing from it was analysed`. A misspelt or stale entry (`com.jcraft.cxf` for
`org.apache.cxf`) otherwise makes a clean, silent run over the code it meant to name. "So far": an
entry naming a package that only a later test loads is named too, and is harmless. It goes to stderr
beside the reports rather than through SLF4J, so a build that binds `slf4j-nop` still shows it (#2066).

`runner.carriers.held test=... heldBy=...` is logged at WARN for each run that uses platform threads
because an earlier test's spinning threads keep every virtual thread from starting (#1786). See
[troubleshooting](../TROUBLESHOOTING.md).

`runner.schedule.unpointed test=...` is logged once per run of a test with
`controlledSchedule = true`, at the first round that reached no scheduling point: no field access or substituted call was
woven (the agent is not attached, `fields=true` and `collections=true` are off, or the body's
classes are outside `includes=`) and
nothing called `AsyncTestContext.schedulePoint()`, so each worker ran its body whole and the round
interleaved nothing. Every controlled round also logs `runner.schedule.round ... steps= switches=
escapes= fallbacks= outside=` at DEBUG; `escapes=0` and `outside=0` are what make its seed replay
exactly. `outside=` counts work of the run that started on a thread the round does not control, such as a
scheduled task ([#2297](https://github.com/PIsberg/async-test-lib/issues/2297)). `fallbacks=` counts
the grants made when every ready worker waited on a lock the schedule saw held: a deadlock in the
body, or a hold the schedule did not see released, such as a wait the agent did not weave.

`runner.pinning.unattributed test=... events=<n>` is logged per test rather than per JVM, because
it is about that test's body. `VirtualThreadPinningDetector` reads the JVM's own
`jdk.VirtualThreadPinned` JFR event on a run with virtual workers, and JFR reports every virtual
thread in the JVM with no parent: a pin on a thread started in code the agent does not weave, or in
a test running in parallel, cannot be attributed to this run and is counted here instead of
reported. With the agent attached (`collections=true`) a thread a worker starts through woven code
is attributed (#983). Otherwise pin in the `@AsyncTest` workers themselves to have the pin
reported. A call site that pinned in one round only is not reported
either (class loading on first use is the usual cause), and is counted at DEBUG in
`runner.pinning.single-round test=... sites=<n>`. A site counts as pinning again only at the same top
frame, so two JDK classes first initialized under one call site in two different rounds count as two
single-round sites, and a wait for another thread's initializer counts again only for the same class,
because through `Class.forName` every class's wait pins at one native frame (#1038). A pin inside the agent's own class-file
transformer, or inside the library's own bookkeeping rather than a woven hook delegating the body's
call, is the instrumentation's rather than the code's and is counted at DEBUG in `runner.pinning.instrumentation test=... events=<n>`. A JDK lock
the JVM contended on inside its own critical section, while it loaded or initialized a class
(`Freeze or preempt failed (2) (Contended monitor enter)` with a JDK frame on top), is the JDK's and
is counted at DEBUG in `runner.pinning.critical-section test=... events=<n>`. So is a contended enter
on a JDK lock under the JVM's own upcall into Java, call-site linkage interning a `MethodType` for a
lambda on first use (`Native or VM frame on stack (Contended monitor enter)`, a JDK frame on top, no
native method outside the JDK on the stack), in `runner.pinning.vm-upcall test=... events=<n>` (#1248).
A JVM without a usable JFR logs
`pinning.jfr.unavailable` once at DEBUG, and the detector keeps its recording feed.

### When a detector leaves a note

Some detectors write notes that are not findings, such as `SynchronizedNonFinalDetector`'s
undecided slot, which names the four-argument `recordLockObject` call that would decide it, or the
count of `synchronized (owner.field)` entries its agent feed stopped tracking past 4,096 owners. A
report is printed only when it has a finding, so the runner logs the notes of a report that has
none at INFO, once per run (#816):

```
runner.detector.note test=… detector=SynchronizedNonFinalDetector notes=1 note="Holder.lock: synchronized on 6 different objects. … recordLockObject(lock, \"lock\", Holder.class, this)."
```

One event per distinct note, at most three per detector per run; `notes=` is the total. A note
beside a finding stays in that report's text and is not logged again. Nothing here fails a test.

Only a note that asks you to change a recording or a registration is logged, because it is the
one thing that stops the detector from deciding anything. A note that is background for a finding
(context that correct code produces too) stays in the report text and is not logged on a clean run.
The decision per detector (#816):

| Detector | Logged on a run with no finding | Background only, not logged |
|---|---|---|
| `SynchronizedNonFinalDetector` | an undecided slot, naming the `recordLockObject(lock, fieldId, ownerClass, owner)` call that decides it | nothing else |
| `ConditionVariableDetector` | recorded awaits still open on a condition registered without its lock (register it with `registerCondition(lock, condition, ready, name)`); threads parked with no predicate registered; a predicate that threw; a registered lock that did not make the condition | an idle consumer, a signal with nobody waiting, a wakeup with no recorded signal (a spurious wakeup reads the same), a lock held or contended at analysis, an await abandoned in an earlier round or left without its exit |
| `ExchangerDetector` | ends recorded on a thread that recorded no start there, which close nothing, per exchanger | recorded timeouts and interrupts, interrupts after the round timed out, `null` payloads |
| `ReentrantLockDetector` | a lock held at analysis by a thread that never recorded taking it (call `recordLockAcquired` on the thread that takes it); the waits recorded with the lock-less `recordStarvation(threadName, waitTimeMs)`, counted in one note | a holder still running, a wait the lock did not corroborate, `tryLock()` timeouts |
| `PhaserDetector` | nothing | a terminated phaser, a timed wait whose phase advanced later |
| `WakeupDetector`, `SharedByteBufferDetector` | nothing | a notify with nobody waiting, and absolute-only buffer access from many threads, both what correct code does |
| `CyclicBarrierDetector`, `ABAProblemDetector`, `LockDowngradeDetector`, `BlockingQueueDetector` | nothing | their context (what broke a barrier, A-B-A cycles, downgrade-shaped sequences, queue context) is printed only inside a finding |

A third-party detector on the SPI path carries no notes.

## 8. Troubleshooting

| Symptom | Likely cause & fix |
|---------|--------------------|
| **No events at all** | (1) Agent not attached — confirm the `-javaagent:` flag or that `selfAttach()` ran (and did not throw). (2) Not running inside an `@AsyncTest` — `ConcurrencyRunner` attaches the `TelemetryBridge` for the duration of a run; outside one, register a consumer yourself with `TelemetryBridge.activate(...)` or `TelemetryRegistry.start(callback)`. (3) `detectAtomicityViolations` is disabled for that test, so there is no detector to feed. (4) The registry was stopped — call `TelemetryRegistry.start(...)` again. |
| **No events from *some* classes** | Those classes are outside `includes=`, or caught by a built-in ignore / `excludes=`, or the access is a direct field access rather than a getter/setter call. Turn on `debug=true` and look for `Instrumented <type>` lines. |
| **`Left the classes of class loader <loader> unwoven` in the log** | That loader cannot find the library, so weaving its classes would make them fail with `NoClassDefFoundError` (#1833). They run unwoven, and their accesses are not recorded. This is expected for plugin hosts and code generators that isolate their classes. To have them recorded, put `async-test-lib` where that loader can find it. |
| **`Failed to instrument <type>` in the log** | That class could not be woven; it is simply not instrumented (the rest still are). Run with `debug=true` for the full stack trace to see why. |
| **`IllegalStateException` from `selfAttach()`** | The JVM forbids self-attach. Start the test JVM with `-Djdk.attach.allowAttachSelf=true` (see the [build snippets](attaching.md#34-build-snippets-for-self-attach)) or use the `-javaagent:` launch flag instead. |
| **`Agent failed to start!` and `call constructor on InstrumentationImpl failed` under surefire 3.6.0** | The JDK wrote its dynamic-agent warning from a thread surefire 3.6.0 cannot capture output on. Add `-XX:+EnableDynamicAgentLoading` next to `-Djdk.attach.allowAttachSelf=true` (see the [build snippets](attaching.md#34-build-snippets-for-self-attach)). The `IllegalStateException` from `selfAttach()` names only `-Djdk.attach.allowAttachSelf=true`, even when that flag is already set. |
| **Double events after both premain and selfAttach** | This cannot happen — all entry points share a single at-most-once install gate; the second attach is a no-op. If you see duplicates, you likely registered the callback twice or have two consumers. |
| **`IllegalStateException` from `forCurrentContext(...)`** | Either there is no active `@AsyncTest` context on the current thread (call it from the test body/worker, not a `@BeforeEachInvocation` hook), or `detectAtomicityViolations` is disabled for that test. |
| **Startup is slow** | The default match weaves the whole classpath. Scope it: `includes=com.myapp`. |
