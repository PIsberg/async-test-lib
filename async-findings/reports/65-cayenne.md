# Apache Cayenne 4.2.3 leaves an old row in its shared snapshot cache after a read overlaps a commit (high); gone in 5.0-RC1

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. cayenne-server 4.2.3 (latest 4.2 release) and cayenne 5.0-RC1, H2 2.5.252, embedded-postgres 2.2.3 with PostgreSQL 19.0.0 binaries, PostgreSQL JDBC 42.7.15, read from Maven Central metadata 2026-12-03. Probe `cayenne/`, agent `fields=true;collections=true`, `includes=com.example;org.apache.cayenne`, license mock mode.

Picked for severity: Cayenne is an ORM whose contexts share a row cache by default, so a wrong entry there reaches every request.

## Cayenne 4.2.3: a lookup by primary key keeps returning the old row [high]

`cayenne/src/main/java/com/example/StaleSnapshot.java` (no async-test-lib). 200 accounts per run, one at a time: writer threads make 20 attempts each to add one to the balance (new context, `Cayenne.objectForPK`, `commitChanges`), reader threads only look the account up. After all threads have stopped, the lookup in a new context is compared with the row read over JDBC.

| Writers, readers, setup | Accounts stale at the end, of 200 |
|---|---|
| 1 writer, 4 readers, optimistic lock, H2 | 197, 193, 194, 192 |
| 1 writer, 1 reader, optimistic lock, H2 | 200, 200 |
| 1 writer, 4 readers, optimistic lock, PostgreSQL | 197, 198, 196 |
| 8 writers, no readers, optimistic lock, H2 (4 runs) | 190 to 195 |
| 8 writers, no readers, optimistic lock, PostgreSQL (1 run) | 142 |
| 2 writers, no readers, optimistic lock, H2 | 107, 96 |
| 1 writer, no readers (control, H2) | 0 |
| shared cache off (controls: 1+4 and 8+0, H2 and PostgreSQL) | 0 |

What an application sees:

- **With optimistic locking the account can no longer be written.** In every stale account, 20 further attempts through `objectForPK` all failed with `OptimisticLockException`. In the first stale account of each run the lookup was still old 5 seconds later; running an `ObjectSelect` query for the row repaired it. With one writer and four readers, 3020 to 3209 of 4000 attempts failed.
- **Without optimistic locking (an entity with no `lock-type`) updates are lost silently, with one writer.** One writer, four readers, 4000 commits that all succeeded: the rows added up to 2452, 2466, 2493 and 2445 on H2 (36 to 62 accounts still stale at the end) and to 2622, 2567 and 2596 on PostgreSQL (32 to 40). With the shared cache off, and with no readers, they added up to 4000.

`SnapshotCacheProbeTest` (8 threads, 100 rounds, 16 accounts, H2, optimistic lock), 3 runs: 6, 9 and 6 of the 16 accounts stale at the end, 112 to 262 of 800 bodies gave up after 200 refused attempts, and 5 to 9 lookups made after a thread's own commit showed an older balance. Committed increments and row sums always agreed.

### 5.0-RC1

The same program ported to 5.0-RC1 (`cayenne/plain5/`, H2): **0 stale accounts** in every setup above that was run (8+0, 2+0, 1+1, 1+4 three times, 1+4 without locking twice, cache off), and 4000 of 4000 commits and increments with one writer.

Cause, read in the sources, with the exact interleaving not established: in 4.2.3 `DataRowStore` takes no lock around its updates; a fetched row is stored after a separate "is it cached?" check, and a commit whose version does not match the cached one removes the entry. In 5.0-RC1 rows carry a per-statement version and the newer one is kept through an atomic `merge` ([CAY-3047](https://issues.apache.org/jira/browse/CAY-3047), whose description gives performance and concurrent loading as the goals). `DataRowStore` on the `STABLE-4.2` branch was last changed in 2024.

A search of the CAY project in Apache Jira (four text queries) found no issue describing the 4.2 behaviour. Not reported upstream.

Workarounds seen to work here: `cayenne.DataDomain.sharedCache=false` on 4.2.3, or 5.0-RC1, which is a release candidate with API changes.

## async-test-lib

No new defect. The finding was caught by the probe's own assertions. Two detectors reported, both PROMPT: `AtomicityValidator` (fields of Cayenne's `ConcurrentLinkedHashMap`, `IDUtil` and `NestedQueryCache`) and `SharedCollectionDetector` (`DataRow` instances written by one thread and read by others). Neither names `DataRowStore`, and whether either report is a real race was not checked.

## Not verified

- One JVM; remote cache notifications between nodes were not run.
- Relationships, prefetches, the query cache and nested contexts were not run.
- 4.2.2 and earlier, and 5.0 milestones, were not run.
- 5.0-RC1 was run on H2 only, and not through the `@AsyncTest` probe.
