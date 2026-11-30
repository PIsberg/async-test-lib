# XStream 1.4.21: no defect; SharedCollectionDetector misses a lock held by a wrapper's wrapper

**Verdict:** no XStream defect. A shared, configured `XStream` round-tripped 1800 objects of four cold classes from six threads with no error and no change. SharedCollectionDetector reported "`java.util.WeakHashMap`: write operations from 6 threads (writes: 1800) - DATA CORRUPTION RISK". Every one of those writes holds `Collections.synchronizedMap`'s mutex, one wrapper above the map. **This is a false positive in async-test-lib, reproduced by a minimal control.** A `synchronizedMap` placed directly around a `WeakHashMap` is recognised. One placed around a map that forwards to a `WeakHashMap` is not.

## How @AsyncTest was used

Probe: `async-findings/probes/xstream/`, class `XStreamSharedInstanceProbeTest`.

- One `XStream` per test, configured in `@BeforeEach` with `allowTypes` for four public classes `P0`..`P3` (a `String`, an `int` and a `List<String>` each). XStream's FAQ calls a configured instance thread-safe.
- Body: build a random `P`, then `fromXML(toXML(o))`, then compare the class and the re-serialised XML. Errors and mismatches are counted.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;com.thoughtworks.xstream`. async-test-lib was built from main `1da56ee68` (PR #1584 merge).

## Output

```
[AsyncTest] SharedCollectionDetector trust=PROMPT
  Concurrent Write Violations (data corruption risk):
    - java.util.WeakHashMap (WeakHashMap): write operations from 6 threads (writes: 1800) - DATA CORRUPTION RISK
    - java.util.HashMap (HashMap): write operations from 6 threads (writes: 14) - DATA CORRUPTION RISK
  Mixed Read-Write Violations (visibility risk):
    - com.thoughtworks.xstream.core.util.OrderRetainingMap: written by 1 thread, read by 5 threads without visible synchronisation
[AsyncTest] NonAtomicConcurrentMapUpdateDetector trust=VERDICT
  - Non-atomic 'get-then-put' on SynchronizedMap@1 for key 'com.example.XStreamSharedInstanceProbeTest$P3' performed by 3 threads
  ... (P1, P2)
```

## Analysis

- **The WeakHashMap.** 1800 writes, one per body, means the string intern cache in `StringConverter`. From the 1.4.21 sources, `StringConverter.java` line 73 builds it as `Collections.synchronizedMap(new WeakCache())`. `core/util/WeakCache` is a `Map` that forwards to its own `WeakHashMap`, and its javadoc says that map "is not thread-safe". The `synchronizedMap` mutex covers every call into `WeakCache`, so every `WeakHashMap.put` runs under it. XStream is correct here.
- **The VERDICT on `SynchronizedMap@1`.** Keyed by class, this is `CachingMapper.realClassCache` (`Collections.synchronizedMap(new HashMap(128))`): look up a class name, resolve it on a miss, then put. Two threads resolving the same name put the same `Class`, so nothing is lost. It is a memoizing cache, the same verdict as the JEXL and Joda-Time caches in this hunt.
- The 14-write `HashMap` and `OrderRetainingMap` were not traced.

## The async-test-lib finding

Controls in `probes/controls/`, each `@AsyncTest(threads = 6, invocations = 300, detectAll = true)`, with a body that puts a random key in 0..63 when absent:

| Control | Map | SharedCollectionDetector |
|---|---|---|
| `E17SyncWrapperOverForwardingMapTest` | `Collections.synchronizedMap(new Forwarding())`, where `Forwarding` forwards `get`/`put` to its own `WeakHashMap` (XStream's shape) | **"java.util.WeakHashMap: write operations from 6 threads (writes: 68) - DATA CORRUPTION RISK"** |
| `E18SyncWrapperOverWeakHashMapTest` | `Collections.synchronizedMap(new WeakHashMap<>())` | silent |

The detector treats a synchronized wrapper's mutex as a guard only for the collection the wrapper holds directly. A delegating map one level down is not covered. The detector's message already says that a lock it was never told about is not observed. Here the lock *is* a JDK synchronized wrapper, which it otherwise recognises, so a user who wrote correct code gets a "data corruption" report.

A side observation, not pursued: E17's body (`get`, then `put` on a miss) drew four NonAtomicConcurrentMapUpdateDetector VERDICT findings. E18 has the identical body and drew none. One check-then-act gets opposite verdicts depending on what sits under the wrapper.

**Proposed fix (not implemented):** count an access as guarded when the thread holds the monitor of *any* collection object that is calling into it, not only the wrapper's direct delegate. That works when the wrapper's mutex is the wrapper itself, as `Collections.synchronizedMap` uses by default. Alternatively, record `Collections.synchronizedMap`'s mutex as held for the duration of each call it forwards, so everything below it inherits the guard. Pin it with E17 (silent) and E18 (silent).

## Fix

- **XStream:** nothing needed.
- **async-test-lib:** the guard propagation above. It is PROMPT tier, so nothing fails, but the finding claims data corruption in correct code.
