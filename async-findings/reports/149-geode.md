# Apache Geode 2.0.4: Region.remove(key, value) returns true to every racing caller

Build: `org.apache.geode:geode-core` 2.0.4 (latest on Maven Central, lastUpdated 2026-11-13), loner cache in one JVM (`mcast-port=0`, `locators=`), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/geode](../probes/geode). Agent: `includes=com.example;org.apache.geode`, alone and with `fields=true;collections=true`.

Picked for severity: a data grid whose `Region` is a `ConcurrentMap`; `remove(key, value)` is the standard "claim this item once" primitive (work queues, leases, dedup), and a wrong `true` means two callers both own the item.

## Result

One defect, confirmed by a patch. `Region.remove(Object key, Object value)` returns `true` when the entry exists but another thread has already removed it (a region entry in the removed state). The caller gets `true` although it removed nothing, so several threads each believe they removed the mapping. The `ConcurrentMap.remove(key, value)` contract allows exactly one `true`.

Cause (geode-core 2.0.4 sources): `LocalRegion.remove(key, value, callbackArg)` returns `true` unless `EntryNotFoundException` is thrown. It calls `getDataView().destroyExistingEntry(event, true, value)`, and `LocalRegionDataView.destroyExistingEntry` (line 56) calls `ir.mapDestroy(...)` and discards the boolean it returns. In `RegionMapDestroy.handleExistingRegionEntry` the "already removed" branch does `if (expectedOldValue != null) { abortDestroyAndReturnFalse = true; return; }`, which makes `mapDestroy` return `false` without throwing, and `remove` reports success. A key that is absent altogether takes another path and throws, which is why single-threaded tests pass.

| Probe | Setup | Result |
|---|---|---|
| `Single` | 1 thread, wrong value, present, absent, never present | `false`, `true`, `false`, `false`: correct |
| `RemoveKV` | LOCAL, 8 threads race `remove(k,"a")` on one present key, 1,000 rounds | 998 of 1,000 rounds have more than one `true`; 6,370 `true` for 1,000 removals; max 8 of 8 |
| `RemoveKV` | REPLICATE (loner), same | 938 of 1,000 rounds wrong; 3,984 `true` |
| `RemoveKV` | PARTITION, same | 0 of 1,000 wrong |
| `RemoveKV -Dop=replace` | `replace(k,"a","b")` on LOCAL, REPLICATE, PARTITION | 0 of 1,000 wrong each |
| `Lis` | 8 threads, 16 keys, `putIfAbsent` and `remove(k,v)` | creates 905, `true` removes 997 (more removals than creations is impossible); `afterDestroy` events 900 |
| `Lis` | same with `remove(k)` or `destroy(k)` | removes equal `afterDestroy` events, 0 lost |
| Patched control | `LocalRegionDataView.destroyExistingEntry` throws `EntryNotFoundException` when `mapDestroy` returns `false` and a value was expected (`src/patch`, 4 lines, put first on the classpath) | `RemoveKV` 0 of 2,000 rounds wrong, exactly one `true` per round; `Lis` removes 916 equal events 916 |

The listener accounting is correct: only the return value is wrong, the extra `true` calls produce no extra `afterDestroy`. Transactions, `putIfAbsent` (500 of 500 single winners), `replace(k,old,new)` as a counter CAS (4,000 of 4,000), a transactional counter (4,000 of 4,000 after 45,011 conflicts), transfers (final sum 8,000 of 8,000), entry TTL expiry (size 0 after expiry) and LRU entry eviction (size 100 of max 100) were clean. A read-only transaction over 8 keys saw a sum different from the total in 13 of 160 snapshots; Geode transactions are documented as not snapshot isolated, so I do not count it.

## Upstream search

Apache JIRA project GEODE, read only through the REST search (5 queries on `remove`, `expectedOldValue`, `destroyExistingEntry`, `ConcurrentMap`): nothing about a wrong return of `remove(key, value)`. Closest are GEODE-6261 (closed, a transactional remove that does not find the expected value) and GEODE-5348 (open, EntryNotFoundException on a retried destroy). Not known upstream as far as I could find; GitHub issues of apache/geode were not searched beyond one query.

## async-test-lib

`RemoveClaimTest`: 8 workers, 50 rounds, 200 keys, `putIfAbsent` then `remove(k,"a")`; `detectAll = true`. A key cannot be removed more often than it was created.

| Agent | claims vs creates | Test time | Reported |
|---|---|---|---|
| off | 79,174 vs 78,224 (950 extra) | 10.2 s | nothing |
| default | 78,127 vs 73,966 (4,161 extra) | 30.9 s | `AtomicityValidator` PROMPT on 39 Geode internal fields (`EntryEventImpl`, `AbstractRegionMapPut`, entry `nextEntry`, `valueField`); none names `remove` |
| `fields=true;collections=true` | 76,275 vs 65,350 (10,925 extra) | 176.6 s | `AtomicityValidator` PROMPT on entry `value`, `nextEntry`, `Segment.count`, `LocalRegion.initialized` |

No configuration reported the wrong return value; the only signal was my own count. The PROMPT lines point at Geode's own per-entry state, which is guarded by `synchronized (regionEntry)` and is not the defect. Drafts: [issue](../drafts/mapstructlike-issue-1.md) (contract check for conditional ConcurrentMap operations), [comment on #1973](../drafts/mapstructlike-comment-on-1973.md) (17x slowdown with fields and collections), [comment on #1871](../drafts/mapstructlike-comment-on-1871.md).

## Running it

```bash
cd async-findings/probes/geode
export JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=8 -Drounds=1000 -Dshortcut=LOCAL -cp "$CP" com.example.RemoveKV   # more than one true per round
java -Dmode=removeKV -cp "$CP" com.example.Lis                                   # removes exceed creates
# patched control
mkdir -p target/patch && javac -d target/patch -cp "$CP" src/patch/java/org/apache/geode/internal/cache/LocalRegionDataView.java
java -cp "target/patch;$CP" com.example.RemoveKV                                 # exactly one true per round
mvn -B test -Dtest=RemoveClaimTest              # add -Dprobe.agent= to run without the agent
```

## Not verified

- Client/server and multi-member regions (loner only), disk persistence, `DistributedLockService`, transactions on PARTITION, the other `Region` operations with an expected value (`replace` was clean), `close()` during use, Linux, async-test-lib main.
- The exact interleaving: I read the "already removed" branch in the sources and confirmed the fix by patch, but did not trace a single failing thread through a debugger.
