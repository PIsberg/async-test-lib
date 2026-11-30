# Jetty util 12.1.15: QueuedThreadPool under @AsyncTest

**Verdict:** the detector's observation is true at the end of the run, but the pool is not leaking threads. The
pool's workers stop when `stop()` is called. The difference from a JDK pool with the same lifecycle was not explained.

## How @AsyncTest was used

Probe: `async-findings/probes/jetty/src/test/java/com/example/JettyQtpProbeTest.java`.

- Pool: `QueuedThreadPool(8, 0)`, started in `@BeforeEach`.
- Body: `submitted.incrementAndGet()`, then `pool.execute(ran::incrementAndGet)`.
- `@AfterEach`: wait until `ran == submitted` (up to 10 s), call `pool.stop()`, sleep 1 s, count live threads
  whose name starts with `qtp`, and assert the count is 0 and that `ran == submitted`.
- Annotation: `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`.
- Agent: `includes=com.example;org.eclipse.jetty`.

## Output

Two runs with the same body. Each printed the same shape:

```
[AsyncTest] ThreadLeakDetector trust=VERDICT (a finding means the code is wrong; ...)
[AsyncTest]   finding trust=VERDICT severity=HIGH: qtp1071245351-80: Thread started but never terminated (still alive)
[AsyncTest]   finding trust=VERDICT severity=HIGH: qtp1071245351-81: Thread started but never terminated (still alive)
  ... 8 findings in total, one per qtp worker ...
  THREAD LEAKS DETECTED:
[AsyncTest] DaemonThreadHygieneDetector trust=VERDICT (a finding means the code is wrong; ...)
```

The run's own assertions passed in both runs. `ran == submitted` held, and the `@AfterEach` check printed:

```
PROBE qtp threads alive after stop: 0
```

## Analysis

- The detector reads the workers at the end of the `@AsyncTest` run. The pool is started in `@BeforeEach` and stopped in
  `@AfterEach`, which runs after the detector. So the workers are alive at that point because the fixture
  owns them, not because they leaked.
- After `stop()` and a 1 s wait, no `qtp` thread was alive. Jetty's pool does stop its workers.
- A control with the same lifecycle on `Executors.newFixedThreadPool(8)` (`probes/controls/E7JdkPoolOwnedByFixtureTest.java`)
  printed nothing from the detector. The JDK pool's workers are also alive at the end of the run, so the
  "alive at run end" explanation alone does not account for the difference. The likely candidates are the
  thread names, the daemon flag or the way the workers were started. None was checked.
- `DaemonThreadHygieneDetector` printed a VERDICT line with no detail. Its cause was not investigated.

## Fix

- In Jetty: none. The pool stops its threads.
- In the test: the probe stops the pool after the detector has looked. A body that owns the pool's lifecycle, or a
  pool created and stopped inside the body, would not show this. Neither change was made.
- In async-test-lib: check why the detector flags `qtp` workers and not the JDK pool's workers. Compare the
  daemon flag and thread names of both pools first. Not tested.
- Verification gap: two runs for the Jetty pool, one run for the JDK control.
