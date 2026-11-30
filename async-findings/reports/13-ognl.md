# OGNL 3.4.17: no defect confirmed; SharedCollectionDetector files guarded writes as unguarded

**Verdict:** no OGNL defect confirmed. The probe's invariant held: every `getValue`/`setValue` on four cold bean classes returned the right value, and none threw. SharedCollectionDetector reported "write operations from 5 threads ... DATA CORRUPTION RISK" on OGNL's class caches. **That category is wrong: every write to those maps is made under the map's own monitor.** This is a misclassification in async-test-lib, reproduced by a minimal control. What OGNL really has is a lock-free first read of a plain `HashMap` (double-checked lookup), a data race the detector should have put in its visibility category.

## How @AsyncTest was used

Probe: `async-findings/probes/ognl/`, class `OgnlConcurrentEvalProbeTest`.

- Four public bean classes, so OGNL's per-class caches start cold. Each body builds a fresh bean and a fresh `OgnlContext` (with a public-member `MemberAccess`), then evaluates `name`, `name.length() + n`, sets `n` and reads it back.
- Wrong results and exceptions are counted. `@AfterEach` asserts both are 0.
- `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;ognl`. The default 5 s budget was too small under the full agent: 14 of 300 rounds finished, the cost of the full weave and not a hang. With 300 s the run took 32 s.

## Output

```
[AsyncTest] AtomicityValidator trust=PROMPT
  - ognl.internal.MethodList.resolutions: mixed read/write compound access across 6 threads
[AsyncTest] SharedCollectionDetector trust=PROMPT
  Concurrent Write Violations (data corruption risk):
    - java.util.HashMap (HashMap): write operations from 5 threads (writes: 28) - DATA CORRUPTION RISK
    - java.util.HashMap (HashMap): write operations from 5 threads (writes: 32) - DATA CORRUPTION RISK
    ... (5 maps)
  Mixed Read-Write Violations (visibility risk):
    - java.util.HashMap (HashMap): written by 1 thread, read by 6 threads without visible synchronisation
    - ognl.internal.MethodList (MethodList): written by 1 thread, read by 6 threads without visible synchronisation
```

## Analysis

The many-writer maps are `ognl.internal.HashMapCache.cache`, one per class cache in `OgnlCache`. From `HashMapCache.java` (3.4.17 sources):

```java
public V get(K key) throws CacheException {
    V v = cache.get(key);                        // no lock
    if (shouldCreate(cacheEntryFactory, v)) {
        synchronized (cache) {
            v = cache.get(key);
            if (v != null) { return v; }
            return put(key, cacheEntryFactory.create(key));
        }
    }
    return v;
}
public V put(K key, V value) {
    synchronized (cache) { cache.put(key, value); return value; }
}
```

Every write holds `synchronized (cache)`. Only the first `get` runs without the lock. So:

- **OGNL:** the first `get` reads a plain `HashMap` while another thread may be inserting or resizing under the lock. That is a data race. It can miss an entry, which the locked re-check absorbs. In principle it can also see a cache entry without a happens-before edge to its construction. Neither showed up in the probe. On JDK 8 and later a racing reader does not loop. **Not demonstrated as a failure, so not reported as a defect.** A `ConcurrentHashMap` with `computeIfAbsent` would remove the race at no real cost.
- `MethodList.resolutions` is `volatile`, and the class javadoc describes the resolutions as per-content snapshots. The atomicity signal there is probably benign. Read, not tested.

## The async-test-lib finding

Controls in `probes/controls/`, each `@AsyncTest(threads = 6, invocations = 300, detectAll = true)` with a random key in 0..63:

| Control | Shape | SharedCollectionDetector |
|---|---|---|
| `E15SyncOnFieldCacheTest` | OGNL's `HashMapCache` copied: unlocked first `get`, every write under `synchronized (cache)` | **Concurrent Write Violations: "write operations from 6 threads (writes: 64) - DATA CORRUPTION RISK"**, and no visibility finding |
| `E16SyncOnFieldWritesOnlyTest` | the same with the first `get` removed, so every access is under the lock | silent |

So the detector notices the unguarded reads, which is right, but files them as concurrent writes, and that is wrong. The cause is in `SharedCollectionDetector.analyze()` (main `fc2e6ad1d`, around line 229):

```java
if (writers > 1 && state.sawUnguardedSharing()) {        // concurrent-write category
    ...
} else if (writers == 1 && state.sawWriterBesideAReader && state.sawUnguardedSharing()) {   // visibility category
```

`sawUnguardedSharing()` is true when *any* access was unguarded, including a read. With more than one writer the map always lands in the write category, even when every write was guarded. The visibility category handles only one writer, so this shape, many guarded writers plus unguarded readers, never reaches it.

**Proposed fix (not implemented):** track whether any *write* was unguarded. Report concurrent writes only when one was. When the writes were all guarded but a read was not, report the visibility category, whatever the number of writers. Pin it with E15 (expects the visibility finding, not the write finding) and E16 (silent).

## Fix

- **OGNL (optional hardening, not a confirmed defect):** make `HashMapCache.cache` a `ConcurrentHashMap` and use `computeIfAbsent`, or take the lock for the first `get` too.
- **async-test-lib:** the classification change above. It is PROMPT tier, so nobody's build fails on it, but the message sends a reader looking for unsynchronized writes that do not exist.
