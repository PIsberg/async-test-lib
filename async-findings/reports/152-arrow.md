# Apache Arrow Java 20.0.0 memory: a refused allocation makes fitting allocations fail, confirmed by patch

Build: `org.apache.arrow:arrow-memory-core`, `arrow-memory-unsafe` and `arrow-vector` 20.0.0 (latest on Maven Central, lastUpdated 2026-11-21), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores, `--add-opens=java.base/java.nio=ALL-UNNAMED`. Probe: [probes/arrow](../probes/arrow). Agent: `includes=com.example;org.apache.arrow.memory`, alone and with `fields=true;collections=true`.

Picked for severity: the allocator under Arrow's vectors, Flight, Dremio-style engines and Spark; the documented use is a root allocator with a limit shared by many threads, where a spurious `OutOfMemoryException` fails a query that had room.

## Result

One defect. `Accountant.allocate` (arrow-memory-core, `Accountant.java`) does `locallyHeldMemory.getAndAdd(size)`, compares the new value with `allocationLimit`, and only on refusal does `allocateBytes` call `releaseBytes(size)`. Until that subtract, every thread sees the refused request's bytes. A root allocator with limit 1000 and 100 bytes held has 900 bytes of headroom; while one thread keeps asking for 1000 (always refused, correctly), three threads asking for 64 bytes (always fits) are refused.

| Probe | Setup | Result |
|---|---|---|
| `SpuriousOom` | root, 5 s, 1 thread refused at 1000, 3 threads allocate and free 64 | 367,943 of 16.3 million fitting allocations refused (2.2%) |
| `SpuriousOom -Dchild=true` | same on a child allocator with limit 1000 | 669,092 refused (4.8%) |
| `SpuriousOom`, patched `Accountant` | same, root and child | 0 and 0, 17.7 and 16.5 million fitting allocations succeed |
| `Stress refcount` | 8 threads x 200,000 retain then release on one buffer | refCnt 1 after, 0 bytes after close |
| `Stress transfer` | 8 threads x 20,000 allocate, transfer between 3 children, close both | 0 errors, children sum 0 |
| `Stress shared` | 8 threads x 20,000 transfers of one buffer among 4 children | 0 errors, accounted 1024 once, 0 after close |
| `Stress children` | 8 threads x 20,000 create, allocate, close a child while reading `getChildAllocators` | 0 errors, 0 children left |
| `Stress reserve` | child with 512 reservation, 8 threads x 200,000 allocate 300 and free | 0 errors, root 512 during, 0 after close |

The patch (`probes/arrow/patch/org/apache/arrow/memory/Accountant.java`) checks the limit and adds in one compare-and-set loop when the allocation is not forced, and a level that fails unwinds only what it added, so `allocateBytesInternal` no longer calls `releaseBytes` itself. It was compiled against the 20.0.0 jar and put first on the classpath; I did not run Arrow's own test suite against it, and the failure details (`AllocationOutcomeDetails`) list fewer levels on a refusal. Severity: medium. No data is corrupted and accounting returns to zero; a request that fits fails with `OutOfMemoryException` more often as more threads share a near-limit allocator.

## Upstream search

`gh search issues` on apache/arrow-java for allocator, OutOfMemoryException, race, Accountant, spurious, transient and getAndAdd, and on apache/arrow for Accountant (read-only, 2026-12-06): nothing about a refused request being visible to peers. Related: #1544 (retain overflows the count, open), #906 (retain on a closed buffer revives it, closed), apache/arrow #35960 (accounted size negative on overflow, closed). Not known upstream as far as these searches show.

Reported upstream on 2026-12-07 as [apache/arrow-java#1568](https://github.com/apache/arrow-java/issues/1568), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`AllocatorTest.limitRace`: 4 workers, 4000 rounds, `detectAll = true`, every fourth call asks for 1000, the rest 64. `sharedRefcount` (8 workers, 2000 rounds, retain then release on one buffer) passed silently in every configuration.

| Agent | Fitting allocations refused | Reported |
|---|---|---|
| off | 307 of 12,000 | nothing |
| default | 210 of 12,000 | nothing |
| `fields=true;collections=true` | 2,634 of 12,000 | nothing |

The test passes unless it counts the refusals itself, which the probe does. Draft: [arrow-issue-1](../drafts/arrow-issue-1.md) (P4, detect add, test, undo on one atomic counter). At 20,000 rounds with `fields=true;collections=true` the run hit its 120 s budget at 8,444 rounds (default agent, 20,000 rounds: about 55 s) and printed the generic "ASYNC-TEST DEADLOCK / TIMEOUT DETECTED" banner with lock-ordering advice although the run was making progress; the error text itself says so, so I filed nothing.

## Running it

```bash
cd async-findings/probes/arrow
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java --add-opens=java.base/java.nio=ALL-UNNAMED -Dseconds=5 -cp "$CP" com.example.SpuriousOom
java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$CP" com.example.Stress all
# patched control: compile patch/.../Accountant.java (drop the @Nullable annotations) into target/patch and put it first
mvn -B test -Dtest=AllocatorTest                # add -Dprobe.agent= to run without the agent
```

## Not verified

- Arrow's own test suite against the patch, the Netty allocation manager, Flight and VectorSchemaRoot loading and unloading under threads (documented as single-thread per root), `AllocationReservation` and `AllocationListener` under threads, `newChildAllocator` racing `close` on the parent (only checked with assertions on, by `assertOpen`), debug mode (`-Darrow.memory.debug.allocator=true`), Linux.
- The 2.2% and 4.8% rates depend on the thread mix and the core count.
