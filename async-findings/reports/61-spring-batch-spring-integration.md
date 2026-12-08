# Spring Batch 6 runs a restarted job twice (critical, known upstream); Spring Integration's JDBC lock can be held twice (high)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. spring-batch-core 6.0.0, 6.0.6, 6.1.0 and 5.2.6 (control), spring-jdbc 7.1.0, spring-integration-jdbc 7.2.0, H2 2.5.252, HSQLDB 2.7.4, Derby 10.17.1.0, embedded-postgres 2.2.3 with PostgreSQL 19.0.0 binaries, PostgreSQL JDBC 42.7.15, read from Maven Central metadata 2026-12-03. Probes `spring-batch/` and `spring-integration-jdbc/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a batch framework that runs a payment job twice, and a distributed lock with two holders.

## Spring Batch: two concurrent restarts of a failed job both run [critical, known upstream]

`spring-batch/plain/RestartTwice.java` (no async-test-lib): a job fails once, then two threads start it again with the same identifying parameter at the same moment. 50 failed jobs per run; "twice" means the step ran to completion twice.

| Version | Database | Completed twice, per run of 50 |
|---|---|---|
| 6.1.0 | PostgreSQL 19 (3 runs) | 42, 44, 36 |
| 6.0.6 | PostgreSQL 19 (1 run) | 42 |
| 6.0.0 | PostgreSQL 19 (1 run) | 50 |
| **5.2.6** | PostgreSQL 19 (3 runs) | **0, 0, 0** (the loser got `CannotAcquireLockException` or `JobExecutionAlreadyRunningException`) |
| 6.1.0 | H2 (3 runs) | 50, 50, 49 |
| 6.1.0 | HSQLDB, Derby (3 runs each) | 50 in all six |
| 5.2.6 | H2 (3 runs) | 50, 50, 48 |
| 6.1.0 and 5.2.6, started one after the other | all | 0 (`JobInstanceAlreadyCompleteException`) |

5.2.6 on HSQLDB and Derby gave no comparison: the program died on a duplicate execution id in its concurrent mode, with this plain data source. H2 let 5.2.6 run twice too, so on H2 the isolation level does not provide the protection; PostgreSQL is where the two versions differ.

`BatchStartProbeTest` (8 threads, 100 rounds, H2): 50 of 50 previously failed instances completed twice or more in each of 5 runs, with 317 to 347 overlapping step executions per run. The 50 fresh instances ran once each; the unique constraint on the job instance protects them, though 284 to 335 of the refused starts got `DuplicateKeyException` and not `JobExecutionAlreadyRunningException`.

Cause, read in the 6.1.0 sources: `TaskExecutorJobLauncher.createJobExecution` checks the last execution outside any transaction, and the later `createJobExecution(instance, ...)` inserts without looking again. In 5.2.6 the checks and the insert were one `SERIALIZABLE` method. The reference documentation on main still says that isolation level makes only one of two concurrent launches succeed. The method is unchanged on main (2026-12-03).

Upstream: [spring-batch#5397](https://github.com/spring-projects/spring-batch/issues/5397), open since 2026-05-18, where a commenter already identifies the 5.x regression. The measurements above are not posted there.

## Spring Integration: cleaning the lock cache lets two threads hold one JDBC lock [high]

`spring-integration-jdbc/plain/EvictedLock.java` (no race, no async-test-lib): a component keeps the `Lock` it got from `obtain`, `expireUnusedOlderThan` runs before it locks, and another component obtains the same key. Same result in 3 of 3 runs:

| | Cache cleaned in between | Not cleaned |
|---|---|---|
| Thread one holds the lock | yes | yes |
| Thread two (the kept `Lock`) also gets it | **yes** | no |
| After thread two unlocks, another node can take it while thread one still holds it | **yes** | not reached |

Cause, read in the sources: `JdbcLock.doLock` rejects an evicted lock only if the cache has no entry for the **key** (`locks.containsKey`). Once anyone has obtained the key again there is an entry, so the old object passes. Two objects in one registry share a database client id, so the row accepts both, and either one's `unlock` deletes it. The same line is on main (2026-12-03). `RedisLockRegistry` has the same check on main; read, not run. The same code path is reached when `obtain` evicts because `cacheCapacity` is exceeded; that route was not run.

`LockCleanupProbeTest` (8 threads, 800 bodies, two registries): when one body in four runs `expireUnusedOlderThan(0)` between `obtain` and `tryLock`, 11 runs saw 6 to 15 critical sections with two holders (4 to 12 within one registry). Without the cleanup, 0 in every run. The failures also included `ConcurrentModificationException` ("released in the store due to expiration") although the 60 s lease had not expired.

Not reported upstream at the time; reported on 2026-12-06 as [spring-projects/spring-integration#11878](https://github.com/spring-projects/spring-integration/issues/11878), see [the upstream reports list](../upstream-reports.md). Searches of spring-integration for it found nothing; [#11631](https://github.com/spring-projects/spring-integration/issues/11631) is about the same check failing the other way.

## Spring Integration: an interrupted `tryLock` throws the wrong exception [medium]

`plain/InterruptedWait.java`: a thread interrupted while waiting in `tryLock(30, SECONDS)` gets `CannotAcquireLockException` (cause `InterruptedException`) and its interrupt flag is clear, 5 of 5 runs. `Lock.tryLock` promises `InterruptedException`. The `catch (Exception)` in `tryLock` takes the interrupt of its own `Thread.sleep`. Not reported upstream.

## async-test-lib

No new defect. Neither main finding came from a detector; the probes' own assertions caught them. On Spring Integration `SleepInLockDetector` reported a VERDICT that is accurate (the probe sleeps while holding the lock). On Spring Batch no detector reported.

## Not verified

- One JVM. Spring Batch: two application instances against one PostgreSQL server were not run; threads in one process stand in for them. PostgreSQL ran as the embedded Windows binaries.
- Spring Batch: MongoDB and the resourceless repository were not run.
- Spring Integration: H2 only; the Redis and other lock registries were not run.

## Upstream

The `tryLock` interrupt finding was reported upstream on 2026-12-07 as [spring-projects/spring-integration#11881](https://github.com/spring-projects/spring-integration/issues/11881) with `InterruptedTryLockProbeTest`; see [the upstream reports list](../upstream-reports.md).
