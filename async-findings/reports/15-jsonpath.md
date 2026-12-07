# Jayway JsonPath 3.0.0: the default path cache outgrows its limit under concurrent reads

**Verdict:** confirmed defect (**[P2]**: default `JsonPath.read` cache loses its LRU capacity bound and grows unboundedly under concurrent reads). `com.jayway.jsonpath.spi.cache.LRUCache` is the cache every `JsonPath.read(String, String)` goes through (`CacheProvider`'s default is `new LRUCache(400)`). It changes its map and its recency queue in separate steps. Under concurrent use the two drift apart and the map stops being bounded. An `LRUCache(8)` held **25 to 30 paths without the agent (3 of 3 runs)** and 9 with it (2 of 3 runs). A fix that makes each operation one step under the existing lock passed 5 of 5 runs with the agent and 3 of 3 without. Not submitted upstream. I did not search JsonPath's issue tracker.

## How @AsyncTest was used

1. `JsonPathCacheProbeTest` (`probes/jsonpath/`) went through the public API: `JsonPath.read(json, "$.k" + k)` over 2000 keys, with an `@AfterEach` check that the default cache stays within 400. It passed, because 1800 reads seldom overfill a 400-entry cache. NonAtomicConcurrentMapUpdateDetector still reported the cause:

   ```
   [AsyncTest] NonAtomicConcurrentMapUpdateDetector trust=PROMPT..VERDICT
     - Non-atomic 'get-then-put' on ConcurrentHashMap@1 for key '$.k671' performed by 2 threads
     - Non-atomic 'size-then-remove' on ConcurrentHashMap@1: 241 time(s) a thread checked the map,
       another thread wrote to it, then the first put as if its check still held
   ```

2. Read from the 3.0.0 sources (below), that finding pointed to a bound the probe was too gentle to break. So `JsonPathLruBoundProbeTest` drives an `LRUCache(8)` exactly as `JsonContext.pathFromCache` (line 217 on) drives the configured cache: `get(key)`, then `put(key, compiled)` on a miss, over 32 precompiled paths, four lookups per body.
   - `@AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)`, agent `fields=true;collections=true;includes=com.example;com.jayway.jsonpath`. The same class with no agent is in `probes/jsonpath-noagent/`.
   - `@AfterEach`: no call threw, and `cache.size() <= 8`.

## Output

```
JsonPathLruBoundProbeTest.tearDown:39 LRUCache(8) holds 30 paths ==> expected: <true> but was: <false>   (no agent)
JsonPathLruBoundProbeTest.tearDown:39 LRUCache(8) holds 25 paths ...                                     (no agent)
JsonPathLruBoundProbeTest.tearDown:39 LRUCache(8) holds 30 paths ...                                     (no agent)
JsonPathLruBoundProbeTest.tearDown:39 LRUCache(8) holds 9 paths ...                                      (agent, 2 of 3 runs)
```

With 32 keys in play, 30 held means the bound has effectively stopped working. No exception came up in these runs.

## Analysis

`LRUCache.java` (3.0.0 sources) keeps a `ConcurrentHashMap map` and a `LinkedList queue`. Only the queue operations take `lock`:

```java
public void put(String key, JsonPath value) {
    JsonPath oldValue = map.put(key, value);                 // no lock
    if (oldValue != null) removeThenAddKey(key); else addKey(key);   // lock, per step
    if (map.size() > limit) map.remove(removeLast());        // size check outside any lock
}
public JsonPath get(String key) {
    JsonPath jsonPath = map.get(key);                        // no lock
    if (jsonPath != null) removeThenAddKey(key);             // re-adds the key to the queue
    return jsonPath;
}
```

One way the bound is lost: thread A's `get` finds key K in the map. Thread B then evicts K (`removeLast` takes K off the queue, `map.remove(K)`). A's `removeThenAddKey(K)` puts K back at the head of the queue. The queue now holds K, which the map does not. When K later reaches the tail, the eviction it should drive removes nothing from the map, so the map stays one entry over the limit. Each such interleaving adds a permanent excess. Two threads that both see `size() > limit` and both evict can also under-fill, which is harmless.

Every caller of `JsonPath.read` with a path string uses this cache. A service that evaluates many distinct paths, for example paths with values built in, from several threads keeps growing the cache past 400 entries. The memory is not released.

## Fix

**Candidate, verified:** do each operation as one step under the lock that already exists. A shadowing copy of `LRUCache` in `probes/jsonpath-fix/` and `probes/jsonpath-fix-noagent/` wraps the whole of `put`, `get` and `remove` in `lock.lock()` / `unlock()`. The helpers take the same `ReentrantLock` again, which is reentrant.

- Verified: 5 of 5 passes with the agent and 3 of 3 without. The original failed 2 of 3 and 3 of 3. The jar is not signed, so the shadow in `target/test-classes` (first on the classpath) is the class that ran.
- Cost, not measured: every `get` now takes the lock, and it took it before too, for `removeThenAddKey`, so the extra hold is the map lookup. A `Collections.synchronizedMap` over an access-ordered `LinkedHashMap` with `removeEldestEntry` would be shorter and equally correct. Caffeine is the usual answer, but it would add a dependency.

## Upstream

Commented upstream on 2026-12-07 on [json-path/JsonPath#470](https://github.com/json-path/JsonPath/issues/470) (the same `LRUCache` defect, open since 2018) with `PathCacheBoundProbeTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).
