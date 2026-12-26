# Explicit GC Example

This example demonstrates the **ExplicitGcDetector** (Phase 12, since `async-test-lib` 0.10.0).

## The Problem

`CacheManager.evictAll()` calls `System.gc()` after clearing the cache. In production
code this is a hint to the JVM that can trigger a full stop-the-world collection, causing
unpredictable latency spikes. During concurrent stress tests it inflates operation times
and can cause artificial timeouts that mask real concurrency bugs.

## Why Sequential Tests Miss This Bug

```java
@Test
void part1_evictCache_singleThread() {
    cache.put("user:1", "Alice");
    cache.evictAll(); // calls System.gc() — @Test has no latency assertion
    assertNull(cache.get("user:1")); // ✅ Passes
}
```

No latency or timing assertions exist, and a single GC hint has negligible effect in a
sequential test. The `System.gc()` is invisible to the assertion.

## How `@AsyncTest` Exposes the Bug

```java
@AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW,
        includes = DetectorType.EXPLICIT_GC)
void part2_detectsExplicitGc() {
    CacheManager cache = new CacheManager();
    cache.put("user:1", "Alice");
    AsyncTestContext.explicitGcDetector()
            .recordGcInvocation(Thread.currentThread(), "CacheManager.evictAll");
    cache.evictAll();
}
```

The detector reports:

```
EXPLICIT GC INVOCATION DETECTED:
  - Explicit GC requested by thread 'async-test-worker-3' at [CacheManager.evictAll] — System.gc()
    causes unpredictable STW pauses that corrupt latency measurements and concurrency-timing
    tests
    ... and 11 more like it, different only in numbers
```

## Running the Example

```bash
mvn -f ../../pom.xml install -DskipTests -Dlicense.mock.mode=true
mvn -f pom.xml test
```

The tests pass. Remove `@Disabled` from `part2_detectsExplicitGc`
in `ExplicitGcTest` and run them again: that test fails with the report above.

## The Fix

```java
void evictAllFixed() {
    cache.clear(); // ✅ Clear the data; don't hint GC
}
```

If reclamation timing genuinely matters, use `WeakReference` or a proper eviction policy
(e.g., Caffeine, Guava Cache) rather than `System.gc()`.

## Severity

| Failure mode | Symptom |
|-------------|---------|
| STW pause during stress test | Latency spikes produce artificial timeouts that mask real bugs |
| Production risk | `System.gc()` in production code can stall GC-sensitive workloads for seconds |
