# JBeret starts every concurrent restart of one failed execution (high); Apache Jena's transactions held

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. jberet-se and jberet-core 3.2.0.Final (and 2.2.1.Final), jakarta.batch-api 2.1.1, weld-se-core 6.0.4.Final, jboss-marshalling 2.3.0, wildfly-security-manager 1.1.2.Final, H2 2.5.252, embedded-postgres 2.2.3 with PostgreSQL 19.0.0 binaries, PostgreSQL JDBC 42.7.15, jena-tdb2 6.3.0, read from Maven Central metadata 2026-12-03. Probes `jberet/` and `jena/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode. JBeret needs `--add-opens java.base/java.security=ALL-UNNAMED` on this JDK.

Picked for severity: JBeret is the Jakarta Batch implementation in WildFly, and [report 61](61-spring-batch-spring-integration.md) found the equivalent restart in Spring Batch.

## JBeret: concurrent restarts of one failed execution all start [high]

`jberet/src/main/java/com/example/RestartTwice.java` (no async-test-lib): a job execution fails once, then two threads call `JobOperator.restart` on it. 50 failed executions per run; "twice" means the batchlet ran to completion twice for the job instance.

| Setup | Completed twice, of 50 |
|---|---|
| 3.2.0.Final, H2, both at once (4 runs) | 49, 50, 50, 50 |
| 3.2.0.Final, PostgreSQL 19, both at once (3 runs) | 47, 47, 44 |
| 2.2.1.Final, H2, both at once (1 run) | 50 |
| one restart after the other, H2 (2 variants) and PostgreSQL (3 runs) | 0; the second got `JobExecutionNotMostRecentException` 50 of 50 times |

`RestartProbeTest` (8 threads, 50 rounds, H2; all eight restart the same execution), 5 runs: all 50 instances completed more than once in every run, **up to 8 times for one instance**; 327 to 343 of the 400 restarts were accepted and 277 to 293 runs overlapped another of the same instance.

Cause, read in the 3.2.0.Final sources: `AbstractJobOperator.restart` reads the old execution's status, which stays `FAILED` after a restart, and `restartFailedOrStopped` checks that it is still the most recent execution of the instance, then creates a new one. No lock or transaction spans the check and the insert. The two methods are unchanged on main (2026-12-03).

Not reported upstream at the time. JBeret tracks issues in Jira, which was not searched successfully; a web search and a GitHub search of jberet/jsr352 found nothing. Reported upstream on 2026-12-06 as [jberet/jsr352#783](https://github.com/jberet/jsr352/issues/783), see [the upstream reports list](../upstream-reports.md).

## Apache Jena 6.3.0: held

`TripleStoreProbeTest` (8 threads, 100 rounds, 3 runs): each body adds one to a counter and moves a unit between two accounts in a TDB2 or in-memory transactional dataset, using `WRITE` or `READ_PROMOTE` with retry, then reads. Per run: 400 commits counted in each dataset, totals unchanged, 619 to 632 refused promotions retried, no unbalanced read.

## async-test-lib

No new defect. The JBeret finding was caught by the probe's own assertion; the one detector that reported there, `AtomicityValidator` (PROMPT), named fields of `AbstractExecution` and `JobInstanceImpl` and not the restart check, which is made against the repository.

## Not verified

- JBeret: one JVM. Two servers sharing a job repository, restart through WildFly's management API or the REST service, and the Mongo and Infinispan repositories were not run.
- JBeret: `STOPPED` executions go through the same method; not run.
- Jena: one process; no Fuseki server and no crash recovery.
