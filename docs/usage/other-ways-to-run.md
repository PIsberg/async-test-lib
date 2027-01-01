# Other ways to run

Part of the [Usage guide](../USAGE.md).

## Agent Instrumentation (optional)

Detectors normally observe field access via explicit recording calls (e.g.
`AsyncTestContext.*Detector().recordAccess(...)`). The optional
`se.deversity.asynctest.agent.AsyncTestAgent` — a [Byte Buddy](https://bytebuddy.net) Java
agent — records getter/setter access **automatically, with no source changes**, and can feed
those events straight into a live `AtomicityValidator` via `TelemetryBridge`.

The recommended way is the README quick start's: start the test JVM with
`-javaagent:<async-test-agent jar>=fields=true,collections=true,includes=<your package>`, which
the quick start's Maven and Gradle snippets do for you. With the artifact on the test classpath and
nothing on the command line, the runner loads the agent into the running JVM as a fallback; JDK 21+
warns about that and a future JDK will refuse it ([attaching.md](../agent/attaching.md) has the
rules and the cost). The explicit forms:

```
# 1. Launch flag (static), optionally scoped:
-javaagent:async-test-agent-<version>.jar=includes=com.myapp;excludes=com.myapp.dto,debug=true
```

```java
// 2. Runtime self-attach from test setup (needs -Djdk.attach.allowAttachSelf=true):
@BeforeAll
static void attachAgent() {
    se.deversity.asynctest.agent.AsyncTestAgent.selfAttach("includes=com.myapp");
}
```

It is opt-in: without the artifact on the test classpath, or with `-Dasynctest.agent=off`, nothing
changes. See
**[AGENT.md](../AGENT.md)** for the full guide: the WHY (observer-effect / Heisenbug), all three
attachment paths with Maven and Gradle snippets, consuming events via `TelemetryBridge`, scope
and filtering, `debug=true` diagnostics, limitations, and a troubleshooting table.

## Running without the annotation: `AsyncTestRunner` (1.9.4)

`@AsyncTest` is a Jupiter `@TestTemplate`, so it only runs inside a Jupiter test class. Spock,
ScalaTest, MUnit, kotest and `clojure.test` are engines or frameworks of their own and a Jupiter
template does not run inside them. `AsyncTestRunner` is the same engine as a method call: build
the configuration, hand over the body, read the findings.

```java
AsyncTestConfig cfg = AsyncTestConfig.builder()
        .threads(8).invocations(200).detectAll(true).failOn(FailOn.NONE).build();
AsyncFindings findings = AsyncTestRunner.run(cfg, () -> counter.increment());
findings.assertReported("RaceConditionDetector");
```

Three things to know, each different from the annotation:

- **Detectors are opt-in on the builder.** A bare `@AsyncTest` runs `Preset.ESSENTIALS`;
  `AsyncTestConfig.builder()` starts from deadlock detection alone. Say which detectors you want:
  `preset(Preset.ESSENTIALS)` for the annotation's default (1.13.0+, #931), `presets(...)` for several
  bundles together (1.17.0+), `detectAll(true)` for
  every detector, or `includes(...)` / individual `detectXxx(true)` calls.
- **What it throws is what the annotated path throws.** A failing body surfaces as the engine's
  `AssertionError` with the body's exception as its cause (N workers on one defect are collapsed
  into one error); a hung body as the timeout `AssertionError`; findings at or above `failOn` as
  the gate's `AssertionError` after a clean run; with `failOnBenchmarkRegression` set, a benchmark
  regression as `BenchmarkRegressionException`, after the gate let the run through, so a body
  failure or a gated finding still outranks it. On a clean run the returned `AsyncFindings` holds
  every finding; when the run throws, register your own `AsyncFindings.collect()` around the call
  if you need them.
- **Identity.** The engine names a run after the method it executes; a body has none, so give the
  run a name: `run("checkoutRace", cfg, body)`. The `runner.*` log events then say
  `test=checkoutRace` (1.17.0+, #2349), and the `failOn` message and the finding baseline say
  `se.deversity.asynctest.AsyncTestRunner$BodyHolder#checkoutRace`. Without a name every programmatic
  run is called `run`, so baselining a finding for one of them suppresses it for all.

Inside the body, `AsyncTestContext.get()` and the `recordXxx` hooks work as they do in an
annotated method, and the licence gate applies as it does there.

## Declaring ordering when you record by hand (1.12.3, experimental)

`RaceConditionDetector` and `AtomicityValidator` judge a pair of accesses from two threads by the
locks held at each. Correct code whose ordering comes from somewhere else, an object handed
through a queue, a `Thread.start` and `join`, read as racing. They also consult one shared
happens-before model, `se.deversity.asynctest.diagnostics.HappensBefore`, and a round whose every
conflicting pair that model orders is not reported. The detectors that watch one non-thread-safe
instance through the shared round verdict, the `Shared*` family among them, consult it too: a
thread whose use of the instance the model orders after the previous thread's is not sharing it,
so a `MessageDigest` handed over through a latch or to a started child is not reported, while two
threads using it at once still are. With the agent attached the model is fed from
the calls it already weaves (see [attaching.md](../agent/attaching.md)). A test that records
accesses by hand declares the edges itself, at the point the program makes them:

```java
// producer thread
box.value = 42;
detector.recordFieldWrite(box, "value");
HappensBefore.release(box);          // before the element is published
queue.put(box);

// consumer thread
Box taken = queue.take();
HappensBefore.acquire(taken);        // after the element was received
detector.recordFieldRead(taken, "value");
```

| Call | Where to make it | What it orders |
|------|------------------|----------------|
| `HappensBefore.release(obj)` | before the hand-off: a put, a `countDown`, a volatile write | this thread's accesses recorded so far |
| `HappensBefore.acquire(obj)` | after the matching receipt: a take, a returned `await`, a volatile read that saw the value | everything released through `obj` before it |
| `HappensBefore.fork(child)` | before `child.start()` | the parent's accesses so far, before all of the child's |
| `HappensBefore.join(child)` | after `child.join()` returned | all of the child's accesses, before the parent's later ones |

`obj` is compared by identity. An edge only ever removes a finding: declaring one the program does
not have hides a real race, so declare an acquire only once the value it depends on was actually
observed. `join` of a thread that is still alive is ignored.

A thread the body starts can call the static accessors (`AsyncTestContext.raceConditionDetector()`
and the rest) itself, with or without the agent, and gets the run's own detectors while the run is
going; a thread still running after the run ended gets `IllegalStateException`, because anything it
recorded would arrive after the analysis (#1388).

`RaceConditionDetector` needs no declaration for a field the tracked object's class declares
`volatile`: it treats a recorded write of it as a release of that field and a recorded read as an
acquire of the same field only, so a read of one volatile field receives nothing a write of another
published (#742). It never pairs two reads or a read and a write of it, though two writers still
race. Record the volatile write before making it and the read after it, so a reader that sees the
value always finds the release.

## Manual Legacy Diagnostics

For older Java async patterns that need explicit instrumentation, instantiate the diagnostics directly:

```java
NotifyAllValidator notifyValidator = new NotifyAllValidator();
LazyInitValidator lazyInitValidator = new LazyInitValidator();
FutureBlockingDetector futureBlockingDetector = new FutureBlockingDetector();
ExecutorDeadlockDetector executorDeadlockDetector = new ExecutorDeadlockDetector();
LatchMisuseDetector latchMisuseDetector = new LatchMisuseDetector();
```

Use these for:
- `wait()`/`notify()` vs `notifyAll()` bugs
- unsafe lazy initialization and broken double-checked locking
- blocking on sibling futures inside bounded executors
- single-thread or bounded executor self-deadlocks
- missing `CountDownLatch.countDown()` paths
