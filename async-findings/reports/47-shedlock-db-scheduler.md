# ShedLock 7.12.0 and db-scheduler 17.3.0: no high or critical defect

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1. ShedLock (core, provider-jdbc-template) 7.12.0, db-scheduler 17.3.0, spring-jdbc 7.1.0 and H2 2.5.252 from Maven Central metadata, read 2026-12-03. Probes `shedlock/` and `db-scheduler/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Both were picked for severity: their job is that a task does not run twice, and a payment or a mail sent twice is the cost of failing.

## ShedLock: mutual exclusion held

`ShedLockProbeTest` (8 x 150 = 1200 bodies): four `JdbcTemplateLockProvider` instances over one table as separate nodes, two on application time and two on database time. Each body contends for a long-lived name and for a name first used in that round. 829 locks taken, 0 moments with two holders, nothing threw, no detector report. One run.

## db-scheduler: each task accepted once and executed once

`SchedulerProbeTest` (6 x 100 = 600 bodies): two running `Scheduler` instances over one table; six threads call `scheduleIfNotExists`, each id offered by two threads of a round. 300 ids, 300 accepted, 300 executed, 0 executed twice, nothing threw, no detector report. One run.

## ShedLock after an overrun [low, documented]

`shedlock/plain/OverrunUnlock.java`, ShedLock and H2 only, one thread, 3 of 3 runs:

1. A takes the lock with `lockAtMostFor` 100 ms and works for 300 ms.
2. B takes the lock for 60 s. That is expiry doing its job.
3. C cannot take it.
4. A finishes and unlocks.
5. C takes it, while B still holds it.

So a late `unlock` releases the successor's lock, and the overlap spreads from the pair A and B to a third node. The README says `lockAtMostFor` must be much longer than the task and that otherwise "the resulting behavior may be unpredictable (more than one process will effectively hold the lock)", so this is within the documented contract. An owner condition on unlock would confine the damage; whether other providers have one was not checked.

## What this says

No high or critical finding, and nothing to file against async-test-lib: both probes were silent and passed.

## Not verified

- JDK 27 only, H2 only, one run of each probe.
- Not probed: `KeepAliveLockProvider`, `lockAtLeastFor`, db-scheduler's dead-execution revival and heartbeats, recurring tasks, and lock-and-fetch polling.
- A silent run says nothing about code the agent did not weave; the databases do the exclusion here, and H2 was not included.
