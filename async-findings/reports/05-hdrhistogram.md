# HdrHistogram 2.2.2: WriterReaderPhaser.flipPhase swallows interrupts

**Verdict:** confirmed defect (**[P4]**, low severity: default `flipPhase()` uses `yieldTimeNsec = 0` and is unaffected; only positive `yieldTimeNsec` with active writers clears an interrupt). The detector's interrupt finding is correct, and a deterministic test fails on the released code and passes with a one-method fix. Two other HdrHistogram findings are probably false positives, unverified.

## How @AsyncTest was used

Probes: `async-findings/probes/hdr/src/test/java/com/example/`.

1. `HdrRecorderDrainProbeTest`: a shared `Recorder(2)`. Each body records one random value, and one call in ten drains the recorder under a lock. `@AfterEach` drains once more and asserts that the drained count equals the recorded count.
   - `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 60000)`.
   - The default `timeoutMs` of 5000 ms timed out at 268 of 300 rounds. That was the probe's budget, not a hang, so it was raised.
2. `InterruptFlagFlipPhaseProbeTest`: a plain JUnit test, written to confirm the detector's finding. It sets the calling thread's interrupt flag, holds a writer critical section that another thread releases after 200 ms, calls `flipPhase(10_000_000)`, and asserts that the interrupt flag is still set afterward.

## Output

Detector output from the `@AsyncTest` run on the latest main build:

```
INTERRUPT HANDLING ISSUES DETECTED (InterruptMonitor, FACT; InterruptSwallowingDetector, FACT):
  - InterruptedException caught at org.HdrHistogram.WriterReaderPhaser.flipPhase:247 is neither
    rethrown nor restored, and its method ran during the run
  - Fix: call Thread.currentThread().interrupt(), or rethrow.
```

The repro, before any change to the library:

```
org.opentest4j.AssertionFailedError: flipPhase swallowed the interrupt ==> expected: <true> but was: <false>
```

The repro with a patched `flipPhase` (see fix), in a shadowing copy of `WriterReaderPhaser` in the probe's test sources: `Tests run: 1, Failures: 0`.

## Analysis

- `flipPhase(long yieldTimeNsec)` spins until writers that were in flight have finished. With `yieldTimeNsec > 0` it sleeps in each spin.
- The sleep's `InterruptedException` is caught and dropped, and the comment says "we just woke up earlier than expected". The catch clears the interrupt status and never restores it.
- An interrupt that reaches a thread inside `flipPhase` is therefore lost, and the caller never learns of it. The method is not declared to throw `InterruptedException`, so the caller has no other way to see it.
- Impact is low. The interrupt is lost only when `flipPhase` is called with a positive yield time on an interrupted thread. Callers that check the flag afterwards would miss it.
- The detector's finding is correct about the behaviour. The repro confirms it directly.

## Other findings in the same run (probably false positives, unverified)

- **Atomicity (countsArrayLength, highestTrackableValue):** the detector reports compound and unordered writes to fields of `AbstractHistogramBase` across 3 to 6 threads. Those writes are most likely in constructors of histograms that are not yet shared, which the detector would group by field and not by object. I did not check the grouping, so this is a reading only.
- **LivelockDetector:** reported in the first run, with the 5000 ms budget and the probe timed out. It did not appear in the 60 s run, so I treat it as an artefact of the timeout.

## Fix

**In HdrHistogram (upstream, not done here):** restore the interrupt status after the spin loop instead of inside it:

```java
boolean interrupted = false;
while ((nextPhaseIsEven ? oddEndEpoch : evenEndEpoch) != startValueAtFlip) {
    if (yieldTimeNsec == 0) {
        Thread.yield();
    } else {
        try {
            TimeUnit.NANOSECONDS.sleep(yieldTimeNsec);
        } catch (InterruptedException ex) {
            interrupted = true;
        }
    }
}
if (interrupted) {
    Thread.currentThread().interrupt();
}
```

Restoring the flag inside the loop would make every later sleep throw at once and spin. Restoring it after the loop does not.

- Verified: the repro above fails on the released 2.2.2 code and passes with this change, using a shadowing copy in the probe.
- Not verified: the rest of HdrHistogram's tests with the change. Reported upstream on 2026-12-07 (see Upstream below).

**In async-test-lib:** nothing needed. The detector's finding is correct for this code.

**Test gate for the upstream change:** the repro is the test. It should go into HdrHistogram's own suite, in its style.

## Upstream

Reported upstream on 2026-12-07 as [HdrHistogram/HdrHistogram#231](https://github.com/HdrHistogram/HdrHistogram/issues/231), see [the upstream reports list](../upstream-reports.md).
