# commons-pool2 2.13.1: GenericObjectPool under @AsyncTest

**Verdict:** no invariant was violated. Two detector signals from async-test-lib remain open. The wait signal
contradicts the pool's source, and no minimal reproduction was found. The atomic signal traces to an
unlocked pre-check that the source shows is revalidated under a lock. Neither was confirmed as a bug.

## How @AsyncTest was used

Probe: `async-findings/probes/pool2/src/test/java/com/example/PoolLeaseProbeTest.java`.

- Pool: `GenericObjectPool<Obj>` with `maxTotal = 3`, `maxIdle = 3`, `blockWhenExhausted = true`.
- Factory: `create()` increments a live counter and asserts it is at most 3. `destroyObject()` decrements it.
- Body: `borrowObject()`, then `leased.add(o)` must return true (no double lease). Then, in one call of five,
  `invalidateObject(o)`, otherwise `returnObject(o)`.
- Annotation: `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`, with `@BeforeEach` building a fresh pool.
- Agent: `includes=com.example;org.apache.commons.pool2`.

## Output

Three runs of the full body, with the full detector report enabled:

```
[AsyncTest] AtomicNonAtomicUpdateDetector trust=PROMPT (a prompt to verify; synchronization the library cannot see may make this correct)
[AsyncTest]   finding trust=PROMPT severity=HIGH: Atomic@1: 16 check-then-update sequence(s): a thread read it,
              another thread updated it, then the first updated it with no lock held across its read and update ...
[AsyncTest] SpuriousWakeupDetector trust=FACT (the report states what was observed or recorded; whether it is a bug is your call)
SPURIOUS WAKEUP HAZARD DETECTED:
  - Monitor 'Monitor@1' wait() called outside a condition-checking loop by threads async-test-worker-165,
    async-test-worker-164, async-test-worker-230.
```

- The atomic count was 21, 16, 18 and 17 across four full-body runs, and 20 in an ablation run.
- The wait signal appeared in 2 of the 3 full-body runs. Runs with it also showed the atomic signal.
- The test passed every time: 1 test, 0 failures. The pool never leased an object twice and never exceeded
  `maxTotal`.

## Analysis

### Atomic signal (AtomicNonAtomicUpdateDetector, PROMPT)

Source (commons-pool2 2.13.1):

- `GenericObjectPool.addObject()` line 218 reads `createCount.get() < localMaxTotal` with no lock.
- `create()` (lines 515 to 548) re-tests `createCount.incrementAndGet() > localMaxTotal` under
  `synchronized (makeObjectCountLock)`, and undoes the increment if the pool is full.
- `addIdleObject()` (line 185) accepts a null from `create()`, so a losing pre-check does no harm.
- Reading the code, no path overshoots `maxTotal`. The unlocked read is an optimisation, and the lock-protected
  test in `create()` is the real check.

Ablation (each variant is one run of the same body, `AblateXTest` in the pool probe):

| Variant | Atomic signal | Wait signal | Test result |
|---|---|---|---|
| Full body | yes | yes (2 of 3 runs) | passed |
| `setCollectDetailedStatistics(false)` | yes (20 sequences) | not seen | passed |
| `setBlockWhenExhausted(false)` | not seen | yes | failed: the body does not tolerate a non-blocking borrow that finds the pool exhausted |
| No invalidation (always `returnObject`) | not seen | not seen | passed |

The atomic signal depends on the invalidation path, which reaches `addObject()`. It does not depend on the
statistics code, so the `AtomicLong` counters and the `maxBorrowWaitDuration` CAS loop are not its source.

Controls, all silent (`probes/controls/`):

- E1: 6 threads, 300 invocations, only `AtomicInteger.incrementAndGet()`.
- E4: the pool's `maxBorrowWaitDuration` update as a get, compare, `compareAndSet` retry loop, with no pool.
- E5: an `AtomicInteger` CAS-retry increment.
- E6: `incrementAndGet`, a check, `decrementAndGet` under a foreign monitor, plus a second locked block.

No control reproduced the signal, so the shape that triggers it is not known.

### Wait signal (SpuriousWakeupDetector, FACT)

Source:

- The only `Object.wait` in the pool path is `BaseGenericObjectPool.wait(Object, Duration)`, line 2142, a
  one-line delegate with no loop.
- Its caller is `GenericObjectPool.create()` line 534, inside `synchronized (makeObjectCountLock)`, inside
  `while (create == null)` at line 515. The loop re-tests `create` after every wakeup, and line 516 says so:
  "remainingWaitDuration handles spurious wakeup from wait()".
- So the wait is inside a condition-checking loop. The detector's claim, read against the source, is wrong for
  this site.

Controls, all silent (`probes/controls/`):

- E2 inline: `while (permits == 0) lock.wait()`, with `permits` a field.
- E2 helper: the same loop with `park(lock)` as a helper.
- E2 timed helper: the helper calls `wait(ms, ns)`, as the pool's does.
- E2 named helper: the helper is named `wait(Object, Duration)`, the pool's name.
- E8: a loop on a local `Boolean`, assigned under the monitor, with the wait inside `synchronized`, the same
  shape as `create()`.

None reproduced the signal. The cause is not localised.

## What would settle it

- For the wait signal: find which feature of the pool's `create()` loop the detector reads as "not a loop".
  The candidates are the boxed predicate, the `remainingWaitDuration` arithmetic, or the code path that
  runs the wait with `makeObjectCount > 0`. A minimal reproduction would be the test. None was found in eight
  tries.
- For the atomic signal: a per-field trace of the `AtomicLong` identity in the detector. The report gives only
  `Atomic@1`, so the field cannot be named from the output.

## Fix

- In commons-pool2: none. Neither signal shows a defect in the pool.
- In async-test-lib: for the wait signal, the detector should either follow the caller of a delegating wait
  or stay silent when the wait is inside a loop in a caller. This is a proposal and was not tested. For the
  atomic signal, the detector should treat an unlocked read that is revalidated under a lock as a pre-check. Also
  not tested.
- In the test: the probe passes as written, so it needs no change. It could exclude the detector if the signals
  are judged noise.
