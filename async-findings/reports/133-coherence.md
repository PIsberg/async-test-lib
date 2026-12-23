# Coherence CE 26.10: invokeAll(Filter, processor) loses updates when two requests overlap (patched control passes)

Build: `com.oracle.coherence.ce:coherence` 26.10 (latest on Maven Central, lastUpdated 2026-11-13), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. One storage-enabled member in the test JVM, loopback only (`coherence.wka=127.0.0.1`, `ttl=0`, own cluster name per process). Probe: [probes/coherence](../probes/coherence). Agent: `includes=com.example;com.tangosol;com.oracle.coherence`, alone and with `fields=true;collections=true`.

Picked for severity: a data grid whose entry processors are documented as atomic per entry; a lost update there corrupts counters, balances and inventory without an error.

## Result

One defect, reproduced agent-free and under all three agent configurations; the rest of the surface read clean.

**Defect (high): concurrent `invokeAll(Filter, EntryProcessor)` calls lose updates on one entry.** 1,000 integer keys, value 0. T threads each call `cache.invokeAll(AlwaysFilter.INSTANCE, new NumberIncrementor(null, 1, false))` so 200 calls run in total. Every key must end at 200.

| Setup | Result |
|---|---|
| shipped `coherence-cache-config.xml` (dynamic worker pool), 4 threads x 50 calls | 999 keys at 200, one key at 50, in 3 of 3 runs |
| shipped config, 8 threads x 25 calls | 999 at 200, one key at 25 |
| `thread-count` 2, 4, 8 | one key short in each (100, 51 or 50, 51) |
| `thread-count` 0 (requests run on the service thread) | 1,000 of 1,000 at 200, in every run (12 or more) |
| `invokeAll(Collection keys, ...)`, thread-count 4 | 1,000 of 1,000 at 200 |
| 1 thread x 200 calls | 1,000 of 1,000 at 200 |
| patched `Storage.createQueryResult`, thread-count 4, 3 runs | 1,000 of 1,000 at 200 in each |

The short key appears to be the last one in the sorted binary key order of the request (878 for keys 0 to 999, 655 for keys 0 to 877, 5342 for keys 5000 to 5499), the same key in every run. The values `invokeAll` returned for it show the cause: 200 calls returned only 51 distinct new values (1..51), so several processors read the same old value. That it is the last key in sorted order is an inference from three key sets, not checked in the source. Why only that key loses is not explained; the stale read below is the part that is. Key counts below 878 were not tried with a worker pool, so no size threshold is claimed.

Cause, read in the 26.10 sources jar: `Storage.createQueryResult(Filter, Object[], int, PartitionSet, long)` (line 3141) reads `binValue = mapPrime.get(binKey)`, then `ctxInvoke.lockEntry(this, binKey, false)`, then `status.getBinaryEntry().setBinaryValue(binValue)`. The value was read before the lock, so a request that waited for the lock hands the processor the value as it was before the other request committed. The comment above the re-evaluation says the value is re-read after locking; it is not. The overload at line 3195 has the same shape.

Patched control: [storage-stale-read.patch](../probes/coherence/fix/storage-stale-read.patch) re-reads `mapPrime.get(binKey)` after `lockEntry` in both overloads. I compiled the patched `Storage.java` with javac against the 26.10 jar and put the classes ahead of it on the class path. Patching only the second overload still failed (key 878 at 50 to 51); patching the first fixed it, so the first is the one this path runs. The patch is a control, not a proposed fix: it does not unlock a key whose entry vanished, and I did not run Coherence's own tests.

Clean, with what was exercised (plain Java, 8 threads, agent off, thread-count 0 unless noted):

| Area | Setup | Result |
|---|---|---|
| `invoke` increment | 8 x 200 on one key | 1,600 of 1,600 |
| `lock`/get/put/`unlock` | 8 x 200 on one key | 1,600 of 1,600 |
| `replace(k, old, new)` CAS loop | 8 x 200 | 1,600 of 1,600 |
| `putIfAbsent` | 8 x 200 over 50 keys | 50 winners |
| `async().invoke` | 8 x 500 futures | 4,000 of 4,000 |
| MapListener | 8 x 200 puts; 8 x 800 insert/update/delete on 50 keys; per-key order on 8 keys x 2,000 puts | counts equal the caller's counts; 0 order violations |
| `removeMapListener` | writer running | 0 events after it returned |
| Near cache (invalidation all) | 20 rounds, 200 keys written through the back cache | 0 stale entries after 300 ms |
| ContinuousQueryCache | 8 x 800 put/remove/increment on 100 keys | equal to the filtered cache |
| Write-behind (1 s delay) | 8 x 800 put/remove on 100 keys | store equals cache and expected state |
| Expiry (1 s) | 8 x 200 put/get | 0 wrong values, size 0 after 2.5 s |
| `destroy()` against `getCache()` | 6 threads, 100 destroys | only `IllegalStateException` ("explicitly released/destroyed") and `RequestPolicyException`; no hang |
| `SafeHashMap`, `ObservableHashMap`, `LocalCache` | 8 x 20,000 computeIfAbsent, merge, compute, replace CAS, putIfAbsent | exact; `LocalCache(1000)` ended at 949 units |
| `SegmentedHashMap` | same | `merge` 128,762 of 160,000, `compute` 131,284, CAS 89,014, `computeIfAbsent` ran 108 times for 100 keys |

The `SegmentedHashMap` row is not a defect I claim: the class implements raw `Map` only and its javadoc promises that reads "reflect some state"; the JDK defaults for `merge` and `compute` are documented as non-atomic. `SafeHashMap` overrides them as synchronized, which is the contrast.

## Upstream search

`gh issue list --repo oracle/coherence --state all` for "invokeAll", "EntryProcessor", "lost update", "invokeAll stale", "createQueryResult": nothing on this. Open issue #165 (filtered aggregation double-counts through `Storage.createStreamer`) is a different path. Not filed at the time. Reported upstream on 2026-12-06 as [oracle/coherence#166](https://github.com/oracle/coherence/issues/166), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`InvokeAllTest`: 4 workers, 50 invocations, `detectAll = true`, four-thread service pool, 1,000 keys, no assertion in the body (the cache state is read after the run).

| Agent | Lost update | Reported |
|---|---|---|
| off | yes, one key at 55 of 200 | nothing |
| default | yes, one key at 51 | `AtomicityValidator` PROMPT: 17 or more rows on `Message`, `Poll`, `RequestMessage`, `DaemonPool$WrapperTask`, `MemberSet` fields (per-call message objects), none on cache entries |
| `fields=true;collections=true` | yes, one key at 50 | the same `AtomicityValidator` rows plus `SharedCollectionDetector` PROMPT |

The test passes in all three: the library cannot see the defect, because the stale value lives in a server-side map and a Coherence-internal lock, not in a field or collection of the test. The `Message`/`Poll` rows are the per-call-object shape of #1871 (comment drafted). Detector idea drafted as a P4 issue. Test time was not recorded.

## Running it

```bash
cd async-findings/probes/coherence
JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1" mvn -B -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dcfg=default -Dthreads=4 -cp "$CP" com.example.InvokeAllRepro        # exit 1 and "short key" lines when it loses updates
java -Dprobe.threads=0 -cp "$CP" com.example.InvokeAllRepro                # control: exit 0
java -cp "$CP" com.example.Probe | Probe2 | Probe3 | Probe4                # the clean rows above
mvn -B test -Dtest=InvokeAllTest                                           # add -Dprobe.agent= to run without the agent
```

The patched control: extract `Storage.java` from `coherence-26.10-sources.jar` (partitionedService/partitionedCache), apply `fix/storage-stale-read.patch`, `javac -cp "$(cat target/cp.txt)" -d fixclasses Storage.java`, then put `fixclasses` first on the class path.

## Not verified

- Why only the last key in sorted order is hit, and whether the dynamic pool of the shipped config always has two requests overlapping in a real deployment (it did on 4 of 4 runs here, on one machine).
- The index-aware overload at line 3195 (no index was configured), multiple members, a custom processor class (the default Java serialization filter rejected `com.example` classes, so only `NumberIncrementor` was used), JDK 25, Linux, async-test-lib main.
- Whether Oracle considers this a contract violation; the `invokeAll(Filter)` javadoc was not compared line by line.
