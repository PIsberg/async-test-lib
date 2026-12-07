# Liquibase 5.0.4: concurrent updates leave the changelog lock held [high, fixed upstream, unreleased]

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. liquibase-core 5.0.4 (latest release, published 2026-08-20), axon-eventsourcing 5.4.2, H2 2.5.252, read from Maven Central metadata 2026-12-03. Probes `liquibase/` and `axon/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

## Liquibase: the lock row stays locked after a successful update [high]

`LiquibaseProbeTest` (4 x 15 = 60 bodies), four callers updating the same empty database: 37 callers threw, one of them a `LockException` after the 5 minute default wait, 36 with `Table "DATABASECHANGELOG" already exists`. Every changeset was still applied exactly once. One run.

Plain repros, Liquibase and H2 only, no agent, `-Dliquibase.changelogLockWaitTimeInMinutes=1`:

`liquibase/plain/ConcurrentUpdate.java 4 1`, one database, 6 fresh JVMs: in 6 of 6 the lock row read `locked=TRUE` after all four threads had finished, with 1 or 2 of them having thrown "already exists". The next release (one more changeset), run alone, failed with `LockException` after 60 s every time.

`liquibase/plain/TenantUpdate.java <threads> 25`, **a database per thread**, 3 runs each:

| Threads | updates that returned normally | of those, lock still held | threw |
|---|---|---|---|
| 1 (control) | 25, 25, 25 | 0, 0, 0 | 0 |
| 4 | 100, 100, 100 | **30, 45, 49** | 0 |

So threads that share nothing but the JVM break each other, silently: `update()` returns normally and the next deployment cannot take the lock until someone releases it by hand. Several data sources or tenants migrated in parallel at startup is that shape.

Cause, read in the 5.0.4 sources: `LockServiceCommandStep.cleanUp` ends with `LockServiceFactory.getInstance().resetAll()`, which discards the process-wide factory and with it every other thread's `LockService`. When such a thread then cleans up, it gets a new service whose `hasChangeLogLock` is false and skips the release.

Upstream: [liquibase#7956](https://github.com/liquibase/liquibase/issues/7956) describes this, closed as completed; the fix, [#7957](https://github.com/liquibase/liquibase/pull/7957), was merged 2026-10-09, after the 5.0.4 tag. No release contains it as of this report. The fix was not tested here.

## Axon: optimistic appends held

`AxonAppendProbeTest` (8 x 100 = 800 bodies), `InMemoryEventStorageEngine`: read an account's events and consistency marker, append conditioned on it. 112 committed, 688 rejected, 112 stored, no account with two winners from the same state, nothing unexpected thrown. No detector report. One run.

## Axon: the in-memory engine keeps every stream ever opened [medium]

Read in the 5.4.2 sources: `source` and `stream` add to `openStreams` and nothing removes; `close()` only moves the stream's position. `axon/plain/SourceStreams.java`, one thread, every stream read to the end and closed, one run:

| Reads | streams still held | µs per read in that batch |
|---|---|---|
| 10000 | 10000 | 15 |
| 20000 | 20000 | 19 |
| 40000 | 40000 | 37 |
| 80000 | 80000 | 68 |

The set is a `CopyOnWriteArraySet`, so each read copies all earlier ones, and each commit calls every held stream's callback. The same four `openStreams` lines are on upstream main. A short search of AxonIQ/AxonFramework issues found no report; not reported upstream. It matters where this engine runs long: tests, demos, or an application left on it.

## What this says for async-test-lib

No detector pointed at either defect. For Liquibase the probe's own assertion caught it; the lines drawn were `AtomicityValidator` and `SharedCollectionDetector` at PROMPT, none naming `LockServiceFactory`. No new issue filed: a process-wide singleton reset under other threads is not a shape any current detector claims.

## Not verified

- JDK 27 only, H2 only. Not run on PostgreSQL or another database with real lock behaviour.
- Separate JVMs against one database were not probed; this finding is about threads of one JVM.
- The "already exists" first-start race was observed, not investigated.
- Axon: only the storage engine, not command handling, processors or a persistent store.

## Upstream

The Axon stream leak was reported upstream on 2026-12-07 as [AxonIQ/AxonFramework#5385](https://github.com/AxonIQ/AxonFramework/issues/5385) with `ClosedStreamsProbeTest`; see [the upstream reports list](../upstream-reports.md).
