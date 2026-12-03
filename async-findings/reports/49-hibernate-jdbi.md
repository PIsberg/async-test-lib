# Hibernate 7.4.17 and Jdbi 3.55.0: no library defect, one async-test-lib false VERDICT (#1735)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. hibernate-core 7.4.17.Final (8.0 is still CR), jdbi3-core and jdbi3-sqlobject 3.55.0, H2 2.5.252, read from Maven Central metadata 2026-12-03. Probes `hibernate-orm/` and `jdbi/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode. Report number 48 is reserved.

## Hibernate: ids, sessions and optimistic locking held

`HibernateProbeTest` (6 x 30 = 180 bodies), one shared `SessionFactory`, a pooled sequence with allocation size 5, cold query plans: 180 distinct ids, 0 wrong reads, 103 committed and 77 refused `@Version` increments on three hot rows, balances summing to exactly 103. One run.

One detector line, `NonAtomicConcurrentMapUpdateDetector` (VERDICT, HIGH), on the HQL interpretation cache. Read in the 7.4.17 sources: `QueryInterpretationCacheStandardImpl.resolveHqlInterpretation` does get, translate, put. Threads can translate the same query twice and the later put wins; the probe saw no wrong result. This is the memoizing-cache shape seen before (iteration 44).

## Jdbi: mapping and updates held

`JdbiProbeTest` (6 x 100 = 600 bodies), one shared `Jdbi`, cold on the first round: SQL objects, `@BindList`, bean and constructor mappers. 0 wrong rows, counter 600 of 600, nothing threw. One run. `AtomicityValidator` and `SharedCollectionDetector` reported at PROMPT; not triaged.

## async-test-lib: CompletableFutureCompletionLeakDetector VERDICT on discarded futures [P2, #1735]

The same run reported **31790 uncompleted CompletableFutures** at HIGH, VERDICT. `ConfigCaches.get` allocates an entry holding a future before each `putIfAbsent`; a losing entry is dropped unseen.

`jdbi/src/test/java/com/example/DiscardedFutureTest.java`, no Jdbi, on 1.15.0 and on main c604e0983 (isolated Maven repository, the built jar checked on the class path):

| Subject | Correct? | Result |
|---|---|---|
| lose `putIfAbsent`, drop own future, join the winner's (4 x 50) | yes | 199 uncompleted, VERDICT |
| complete every allocated future (4 x 50) | yes | silent |
| wait on a published future nobody completes (4 x 5) | no | 20 uncompleted |

## What this says

No high or critical finding in either library.

## Not verified

- JDK 27 only, H2 only, one run of each library probe.
- Hibernate not probed: second-level cache, lazy loading across threads, batching, a real database's isolation levels.
- Jdbi not probed: transactions with retry, extensions beyond SQL objects.
