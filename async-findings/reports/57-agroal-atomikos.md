# Agroal 3.3 commits an abandoned transaction when the connection is closed (high); Atomikos 6.0.1 held

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. agroal-pool and agroal-api 3.3, transactions-jta and transactions-jdbc 6.0.1 (`jakarta` classifier), H2 2.5.252, HikariCP 7.1.0 (control), read from Maven Central metadata 2026-12-03. Probes `agroal/` and `atomikos/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a pool that hands one connection to two users, and a transaction manager that commits half a transaction.

## Agroal: a failed hand-written transaction is half committed [high]

`agroal/plain/HalfTransfer.java` (no async-test-lib): auto-commit off, debit, credit, commit, in try-with-resources. The credit violates a constraint, so the code never reaches `commit`. Two accounts of 100; an outside connection reads the total. Same result in 3 of 3 runs after the first:

| Pool | Total after close | Total after the next borrower commits |
|---|---|---|
| Agroal, auto-commit on (default) | **170** | 170 |
| Agroal, auto-commit off | 200 | **170** |
| HikariCP (control) | 200 | 200 |

Cause, read in the sources: on return, `ConnectionHandler.resetConnection` restores auto-commit with `connection.setAutoCommit(true)`, which JDBC defines to commit the open transaction. It does not roll back first. With auto-commit configured off the transaction stays open on the pooled connection, and the next user's `commit` commits it. The same method is on main.

JDBC leaves the effect of closing a connection with an open transaction to the implementation, so this is a pool behaviour, not a specification violation. It is high because the ordinary way to write a transaction turns a failure into a partial commit. It does not apply to connections enlisted in JTA, which I did not probe. The `@AsyncTest` probe saw the same: of 200 bodies that returned a connection with an uncommitted insert, 199 rows were in the table.

Not reported upstream at the time. Four searches of agroal/agroal issues for it returned nothing. Reported upstream on 2026-12-06 as [agroal/agroal#238](https://github.com/agroal/agroal/issues/238), see [the upstream reports list](../upstream-reports.md).

## Agroal: closing one handle from two threads [known, fixed on main]

`AgroalPoolProbeTest` (8 threads, 3 connections, 800 bodies, 266 of them closing one handle from two threads) saw one physical connection with two holders, and a borrower finding auto-commit off, in 2 of 6 runs. In 3.3, `ConnectionWrapper.close` is a check followed by a separate write. Upstream [agroal#229](https://github.com/agroal/agroal/issues/229) describes exactly this and was closed on 2026-11-26 with a `compareAndSet` (AG-326); 3.3 was the newest tag on 2026-12-03. `agroal/plain/DoubleClose.java` did not reproduce a shared session in 5 runs of 20,000 trials; one or two trials per run threw "The object is already closed".

## Atomikos: no half transaction

`AtomikosTimeoutProbeTest`: each transaction inserts into two XA databases (H2 files) and asks to commit between 0.9 and 2.5 s after it began, with a 1 s timeout.

| Run | Transactions | Commit returned | Reported rolled back | In only one database | Committed but missing | Rolled back but present |
|---|---|---|---|---|---|---|
| 1 | 320 | 30 | 290 | 0 | 0 | 0 |
| 2 | 320 | 29 | 291 | 0 | 0 | 0 |
| 3 | 320 | 25 | 295 | 0 | 0 | 0 |

The latest commit that succeeded was asked for at 1049 to 1055 ms and the earliest failure at 1033 to 1074 ms, so the commits straddled the point where the timeout takes effect. Five shorter runs with commits near 1 s (96 transactions each) were also consistent.

## async-test-lib

No new defect. On Agroal it reported `AtomicityValidator` and `SharedCollectionDetector` at PROMPT, naming `ConnectionHandler.transactionActiveCheck`; it did not name the wrapper's close race, which the probe's own assertion caught. On Atomikos two PROMPT detectors reported and no VERDICT or FACT.

## Not verified

- JDK 27 on Windows, H2 only. Other drivers may treat `setAutoCommit(true)` the same way, as JDBC requires, but were not run.
- Agroal: JTA enlistment, XA, pooling-only mode and a build of main were not run.
- Atomikos: no crash recovery, no resource that fails during prepare or commit, one JVM.

## Upstream

On 2026-12-07 the maintainer opened [agroal#239](https://github.com/agroal/agroal/pull/239); `AbandonedTransactionProbeTest` keeps 400 of 400 never-committed rows on 3.3 and 0 with it, auto-commit on and off (comment posted); see [the upstream reports list](../upstream-reports.md).
