# Spring Modulith 2.2.0 runs a listener twice when two resubmissions overlap (high, known upstream)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. spring-modulith-starter-jdbc 2.2.0, spring-boot-starter-jdbc 4.2.0, H2 2.5.252, embedded-postgres 2.2.3 with PostgreSQL 19.0.0 binaries, PostgreSQL JDBC 42.7.15, read from Maven Central metadata 2026-12-03. Probe `spring-modulith/`, agent `fields=true;collections=true`, `includes=com.example;org.springframework.modulith`, license mock mode.

Picked for severity: the event publication registry is an outbox; handling a publication twice repeats whatever the listener does.

## Overlapping resubmissions of failed publications run a listener twice [high, known upstream]

Two application contexts share one database. Every event's listener (`@ApplicationModuleListener`) fails once, then both contexts call `FailedEventPublications.resubmit(ResubmissionOptions.defaults())`.

`ResubmitProbeTest` (8 threads, 50 rounds, H2; each body publishes one event and resubmits on one of the two contexts, no induced delay): **10 to 45 of 400 events were handled successfully twice** in each of 10 runs, 5 to 37 of the second invocations starting while the first was still running. `OneResubmitterControlTest`, the same load with resubmissions made one at a time: 0 in 5 runs.

`src/main/java/com/example/ResubmitTwice.java` (no async-test-lib), 50 failed events, 3 runs per row, listener takes 50 ms:

| Mode | H2 | PostgreSQL 19 |
|---|---|---|
| second context spends 5 ms per publication in its resubmission filter | 32, 32, 27 handled twice | 12, 13, 14 |
| both released from a barrier, no delay | 0, 0, 0 | 0, 0, 0 |
| one after the other | 0, 0, 0 | 0, 0, 0 |

So two calls running in lockstep do not collide; the second has to fall behind between reading the list and claiming a row, which the filter delay forces and ordinary contention in the probe produces.

Cause, read in the 2.2.0 sources: `processPublications` claims each row with `markResubmitted`, whose condition is `COMPLETION_DATE IS NULL AND (STATUS IS NULL OR STATUS != 'RESUBMITTED')`. Once the first claimant's listener has moved the row to `PROCESSING`, the second claim matches again. The condition does not ask that the row still be `FAILED`.

Upstream: [spring-modulith#1971](https://github.com/spring-projects/spring-modulith/issues/1971), open since 2026-10-18, with fix [#1972](https://github.com/spring-projects/spring-modulith/pull/1972) open. Main had the same SQL on 2026-12-03. The issue shows the defect at repository level; the figures above are not posted there.

## Held

Two equal events in flight in one application, one succeeding and one failing, in either order of ending (`EqualEvents`, 3 runs per order, plus distinct events as control): the registry showed one `COMPLETED` and one `FAILED`, and resubmitting completed it. Completion by serialized event is a known topic upstream ([#1008](https://github.com/spring-projects/spring-modulith/issues/1008)); no publication was lost in this scenario.

## async-test-lib

No new defect. The probe's own assertion caught the duplicate; no detector reported.

## Not verified

- One JVM: two Spring contexts stand in for two instances. PostgreSQL ran as the embedded Windows binaries, and only with the plain program.
- The fix in #1972 was not built or run.
- JPA, MongoDB and Neo4j repositories were not run. The deprecated `IncompleteEventPublications` and republication on restart were not run.

## Upstream

On 2026-12-07 `ResubmitProbeTest` was run against the open upstream fix [spring-modulith#1972](https://github.com/spring-projects/spring-modulith/pull/1972#issuecomment-7487572711) applied to 2.2.0: 16 and 7 of 400 events handled twice on the release, 0 and 0 with the PR; see [the upstream reports list](../upstream-reports.md).
