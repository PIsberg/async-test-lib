# cache2k 2.6.1.Final: no defect; SpuriousWakeupDetector misreads a guarded do/while

**Verdict:** no defect in cache2k. The probe's invariant held: the loader ran once per key and every `get` saw the loaded value. Two detector signals came back. The `hitCnt` atomicity finding is real but deliberate, and cache2k documents it. The spurious-wakeup finding is a **false positive in async-test-lib, reproduced in three minimal controls**: the agent treats every wait closed by a `do { } while (cond)` as a wait outside a loop, even when the predicate is tested before the first wait.

## How @AsyncTest was used

Probe: `async-findings/probes/cache2k/`, class `Cache2kLoaderProbeTest`.

- One `Cache<Integer, String>` per test, `entryCapacity(10_000)`, `eternal(true)`, with a loader that counts its calls per key.
- Body: `cache.get(k)` on a random key in 0..31 (a wrong value is counted), then `cache.computeIfAbsent(c, x -> "v" + x)` on another random key.
- `@AfterEach`: every key loaded exactly once, no wrong value.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`, agent `fields=true;collections=true;includes=com.example;org.cache2k`, `-Dlicense.mock.mode=true -Dasync-test.report.full=true`.

Result: `Tests run: 1, Failures: 0`, so the invariant held for 1800 bodies (3600 cache calls) on 32 keys.

## Output

```
[AsyncTest] AtomicityValidator trust=PROMPT (a prompt to verify; synchronization the library cannot see may make this correct)
ATOMICITY VIOLATIONS DETECTED:
Unsafe compound field accesses:
  - org.cache2k.core.CompactEntry.hitCnt: mixed read/write compound access across 2 threads
  - org.cache2k.core.CompactEntry.hitCnt: mixed read/write compound access across 4 threads
  - org.cache2k.core.CompactEntry.hitCnt: mixed read/write compound access across 3 threads
TOCTOU windows:
  - org.cache2k.core.CompactEntry.hitCnt: state changed between check/use windows on 3 threads
  ...
[AsyncTest] SpuriousWakeupDetector trust=FACT (the report states what was observed or recorded; whether it is a bug is your call)
SPURIOUS WAKEUP HAZARD DETECTED:
  - Monitor 'Monitor@2' wait() called outside a condition-checking loop by threads async-test-worker-10. ...
  - Monitor 'Monitor@1' wait() called outside a condition-checking loop by threads async-test-worker-5. ...
```

## Analysis

### hitCnt: correct finding, intended behaviour

`HeapCache.recordHit` does `e.hitCnt++` on a plain `long`. Its javadoc (cache2k-core-2.6.1.Final-sources, `HeapCache.java` around line 480) says: "The hit counter is a dirty counter. In case of multiple CPU cores incrementing the same entry counter, increments will be lost. For the functionality of the eviction algorithm this is not a real loss ..." and that word tearing on 32-bit JVMs is accepted too. The detector is right that increments are lost. The authors chose that trade for speed, so this is no defect. Read from source, not measured.

### Spurious wakeup: false positive, reproduced

The only `wait()` in cache2k-core is `Entry.waitForProcessing` (`Entry.java` lines 410-424), called under `synchronized (e)`:

```java
if (!isProcessing()) {
  return;
}
boolean interrupt = false;
do {
  try {
    wait();
  } catch (InterruptedException ignore) {
    interrupt = true;
  }
} while (isProcessing());
```

The predicate is tested before the first wait and after every wakeup, so a spurious wakeup only loops again. This code is correct.

The cause is in the agent's weaver. `CollectionAccessWeaver.visitJumpInsn` (main at `fc2e6ad1d`, around line 3185) marks a loop back-edge only for a `goto` (javac's `while`), a conditional jump with an exit test before the wait (#1551), or a rotated loop (#710). A `do/while` is closed by a conditional jump with no test before the wait inside the loop. #707 refuses that shape on purpose, because a bare `do { wait(); } while (!ready)` waits before it ever reads the predicate (fixture `DoWhileWaitHandOffBean`). The check looks only inside the loop. It never sees a guard placed in front of the `do`, so the guarded form is reported as well.

Controls, in `probes/controls/`, each `@AsyncTest(threads = 6, invocations = 300, detectAll = true)` with two workers handing one entry back and forth:

| Control | Shape | SpuriousWakeupDetector | Distinct threads named |
|---|---|---|---|
| `E9DoWhileWaitTest` | cache2k's method copied: guard, `do { try { wait(); } catch ... } while (isProcessing())` | fires | 1500 |
| `E10WhileWaitTest` | same method written as `while (isProcessing()) { try { wait(); } catch ... }` | silent | 0 |
| `E11BareDoWhileWaitTest` | guard, `do { wait(); } while (processing)`, no try/catch | fires | 1500 |

E11 shows the try/catch plays no part: the guarded `do/while` alone is enough. All three passed as tests. Verified by running each control, with logs `run-E9DoWhileWaitTest.log`, `run-E10WhileWaitTest.log` and `run-E11BareDoWhileWaitTest.log`.

A second problem showed up in the same output. The finding names every thread that waited: about 35,000 characters on a single line for E9. No cap applies.

## Fix

**In cache2k:** nothing needed.

**In async-test-lib (proposed, not implemented or tested):**

1. Weaver: for a conditional back-edge, also mark the loop when a conditional jump earlier in the method lands at or just before the loop head. That is a guard which enters the loop only once the predicate has been read. `DoWhileWaitHandOffBean` has no such guard, so it still fires. Add E9 and E11 as safe twins next to that fixture in `WaitLoopShapesSample` and `DoWhileMissedSignalWeavingTest`, and check the `MissedSignal*` tests stay green, since they share the back-edge mark.
2. Message: an unguarded `do/while` still re-checks after every wakeup. Its hazard is waiting before the first check, which is a missed signal and not a spurious wakeup. The text "outside a condition-checking loop" is wrong for that shape too.
3. Report: cap the thread list, for example to the first 5 names plus "and N more".

No issue filed yet. This is the second SpuriousWakeupDetector signal in this hunt. The commons-pool2 one has a different cause: the wait sits in a helper `BaseGenericObjectPool.wait(Object, Duration)` with the loop in its caller, a limit the detector's javadoc already states.
