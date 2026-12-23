# Eclipse Collections 13.0.0: `ConcurrentHashMap` resize swallows the caller's interrupt

**Verdict:** confirmed defect (**[P3]**, low severity: `put` waiting on concurrent table resize drops caller's interrupt status). A thread that calls `put` with its interrupt flag set can come back with the flag cleared, when the put has to wait for other threads finishing a resize. The detector named the exact catch block. A plain JUnit test reproduces it without the agent, failing 3 of 3 runs, and a three-line fix passes 5 of 5. This is the same class of defect as the HdrHistogram finding in [05-hdrhistogram.md](05-hdrhistogram.md). Reported upstream on 2026-12-07 (see Upstream below).

## How @AsyncTest was used

Probe: `async-findings/probes/eclipse-collections/`, class `EclipseConcurrentHashMapProbeTest`.

- `org.eclipse.collections.impl.map.mutable.ConcurrentHashMap.newMap(4)`, kept small so it resizes under load.
- Body: `counts.updateValue(k, () -> 0, v -> v + 1)` on 16 keys, and `singletons.getIfAbsentPut(s, Object::new)` on 64 keys.
- `@AfterEach`: no increment lost, and every caller of a key got the same instance. Both held.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`, agent `fields=true;collections=true;includes=com.example;org.eclipse.collections`.

## Output

```
[AsyncTest] InterruptMonitor trust=FACT
Ignored interrupts:
  - InterruptedException caught at org.eclipse.collections.impl.map.mutable.ConcurrentHashMap$ResizeContainer.waitForAllResizers:1948
    is neither rethrown nor restored, and its method ran during the run
[AsyncTest] InterruptSwallowingDetector trust=FACT
  - The catch of InterruptedException at [...ConcurrentHashMap$ResizeContainer.waitForAllResizers:1948] neither rethrows it
    nor restores the interrupt flag, and its method ran on thread 'async-test-worker-0' during the run
```

The probe's own invariants held. The finding came from the detectors alone, and I then confirmed it with a plain test.

## Confirmation without the agent

`probes/eclipse-collections-interrupt/ResizeInterruptReproTest` is plain JUnit with no `@AsyncTest` and no agent. Eight threads meet at a barrier, set their own interrupt flag, and each put 20,000 keys into one `newMap(2)`. Afterwards each thread checks that its flag is still set. Up to 200 attempts are made.

```
threads whose interrupt flag was cleared by put() ==> expected: <0> but was: <2>
... but was: <3>
... but was: <1>
```

It failed 3 of 3 runs, in under a second each.

## Analysis

`ConcurrentHashMap.java` (13.0.0 sources), `ResizeContainer.waitForAllResizers`:

```java
synchronized (this) {
    while (this.resizers.get() > 0) {
        try {
            this.wait();
        } catch (InterruptedException e) {
            // ignore
        }
    }
}
```

When the flag is already set, `wait()` throws at once and clears it. The catch ignores the exception and the loop waits again. Continuing to wait is reasonable, since the resize must finish. Losing the flag is the defect. An executor shutdown or a cancellation that interrupts a thread inside `put` is silently forgotten, so the thread does not stop.

## Fix

**Candidate, verified:** remember the interrupt and restore it after the loop:

```java
boolean interrupted = false;
synchronized (this) {
    while (this.resizers.get() > 0) {
        try { this.wait(); } catch (InterruptedException e) { interrupted = true; }
    }
}
if (interrupted) { Thread.currentThread().interrupt(); }
```

- Verified in `probes/eclipse-collections-interrupt-fix/`: `ResizeInterruptReproTest` passed 5 of 5 runs, each through all 200 attempts.
- Eclipse Collections' jar is signed, so a shadowing class in the same package fails with `SecurityException: signer information does not match`. The fix probe therefore runs against an unsigned copy of the 13.0.0 jar, built with the JDK's `jar` tool, plus the patched `ConcurrentHashMap` in `src/test/java`. That copy is `unsigned/`, referenced with `<scope>system</scope>`. The unsigned jar still holds the original class, so the passing runs show the test-classes copy was the one loaded.
- `ConcurrentHashMapUnsafe` in the same package likely has the same loop. I did not check it.

## Upstream

Reported upstream on 2026-12-07 as [eclipse-collections/eclipse-collections#2010](https://github.com/eclipse-collections/eclipse-collections/issues/2010), see [the upstream reports list](../upstream-reports.md).
