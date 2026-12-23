# Ebean's L2 bean cache keeps a stale entry when a miss overlaps a commit (high); ArcadeDB held

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. ebean and ebean-h2 19.6.0, ebean-agent 19.7.0, H2 2.5.252, arcadedb-engine 26.11.1, read from Maven Central metadata 2026-12-03. Probes `ebean/` and `arcadedb/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: an ORM cache that serves a balance older than the committed one, and an embedded database that could lose or corrupt data.

## Ebean: a cache miss that overlaps a commit leaves the old row cached [high]

`ebean/src/main/java/com/example/SlowRead.java` (no race, no async-test-lib): a reader misses the `@Cache` bean cache, loads the row and is held in a `BeanPostLoad` while a writer updates the account to 100 and commits.

| | Reader held across the commit (3 runs) | Not held (control, 2 runs) |
|---|---|---|
| `db.find` straight after, after 2 s, after 10 more | **0, 0, 0** (row: 100) | 100, 100, 100 |
| Updating the bean `find` returned | **`OptimisticLockException`**, and `find` still returns 0 | saved |

`StaleCache.java`, no holding: one writer increments an account five times while four threads `find` it, 2000 accounts per run.

| Mode | Stale after everyone stopped | Writer read older than its own commit |
|---|---|---|
| another thread clears the bean cache meanwhile (3 runs) | **15, 13, 17**; updating each of them was refused | 40, 61, 70 |
| bean cache left alone (4 runs) | 0 | 1, 0, 0, 0 |
| same entity without `@Cache` (4 runs) | 0 | 0 |

Cause, read in the 19.6.0 sources: after a query, `DefaultOrmQueryEngine.findId` stores the bean with `beanCachePutDirect`, which overwrites without comparing versions. The update after a commit (`cacheBeanUpdate`) does compare versions, but does nothing when there is no entry yet. A reader that loaded before the commit and stores after it therefore wins. Main had the same put on 2026-12-03. A miss is needed: expiry, trimming, `clear` or a first load. The refused update does not evict the entry; how long it survives depends on the cache's tuning, and 12 s was the longest measured.

Not reported upstream at the time. Searches of ebean-orm/ebean found no issue for it; [#726](https://github.com/ebean-orm/ebean/issues/726) (closed) concerned propagation delay. Reported upstream on 2026-12-06 as [ebean-orm/ebean#3910](https://github.com/ebean-orm/ebean/issues/3910), see [the upstream reports list](../upstream-reports.md).

`BeanCacheProbeTest` (8 threads, one updating, one clearing, six reading) **did not catch it**: 0 stale accounts in 8 runs under the agent, in two sizings. The finding rested on the two plain programs until 2026-12-06, when `StaleBeanCacheProbeTest` (6 threads, one round per account, shaped like `StaleCache`: one writer saving five times, one clearing, four finding until the writer is done, then a check after `rendezvous()`) caught it with the agent off: 86 of 2000 rounds stale on 19.6.0, 0 with `patch/skip-stale-cache-put.py`. Since #1945 a detector names it: on 2026-12-22 that probe, cut to 100 rounds and with `detectAll = true` on 1.17.0-SNAPSHOT, gave a `NonAtomicConcurrentMapUpdateDetector` prompt, "Stale write-back", at `DefaultServerCache.put(DefaultServerCache.java:213)`, with 8 and 7 rounds stale in two runs. It names the put over the clearing thread's `clear`; the default preset does not run this detector.

## ArcadeDB 26.11.1: held

| Check | Result |
|---|---|
| `GraphDbProbeTest`, 800 bodies, each a transfer, an insert-if-absent on a unique key and a new edge on one hub vertex, with retries | 800 transfers counted, total unchanged, 200 keys with no duplicate, 800 edges and no unlinked vertex |
| Same with 200 invocations | the 120 s budget ran out at 1416 bodies; every invariant held over them |
| `DeleteRace`: an edge added while either end is deleted; an indexed property changed while the record is deleted; 2000 trials each | 205, 222 and 714 trials committed both; no dangling edge or index entry |
| `IndexWhileWriting`: unique index created while four threads insert, update and delete; 10 trials, 2 runs, plus 1 run after the writers | no key missing, no extra entry, record count right |
| `AsyncCounter`: 4000 asynchronous `n = n + 1` commands, 3 runs | 4000 each time, no error |

## async-test-lib

`NonAtomicConcurrentMapUpdateDetector` reported Ebean's query plan cache (`BeanDescriptor.queryPlanCache`, filled on a miss) at VERDICT in one run and at PROMPT in another. The racing `CQueryPlan` objects are built from the same query, so this is another case of [#1693](https://github.com/PIsberg/async-test-lib/issues/1693): a miss-only fill of values the #1604 equality test cannot excuse. No new issue.

## Not verified

- Ebean: H2 only; the clustered and external cache plugins, query cache and natural-key cache were not run.
- ArcadeDB: one process, embedded; no server, replication or crash recovery. The overlap in `IndexWhileWriting` was arranged by timing and not measured.
