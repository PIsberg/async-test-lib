# Apache Ignite 3.1.0: commit reports success for a transaction Ignite already rolled back on timeout (critical, known upstream)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. org.apache.ignite:ignite-runner, ignite-api and ignite-client **3.1.0** (the latest Ignite 3 release in Maven Central metadata, read 2026-12-04), with the dependency versions Ignite ships. slf4j-simple 2.0.20. JDK **21.0.13.1** with the `--add-opens` list from Ignite's own build, Windows 11. Probe `ignite3/`: one embedded node as a one-node cluster, embedded API and thin client on loopback. Agent `fields=true;collections=true`, `includes=com.example;org.apache.ignite.internal.tx`, license mock mode.

Picked for severity: a distributed database that documents every read-write transaction as serializable. A committed transaction that is not there is data loss.

## A transaction that outlives its timeout is discarded, and commit succeeds [critical]

Read-write transactions have a timeout, 30 s by default. When it passes, Ignite rolls the transaction back on its own. The caller's next `commit` then returns normally.

`Late.java` (no async-test-lib, one write at a time, nothing else running): each case writes 1 over 0 in a transaction with a 1 s timeout that takes 3 s, then reads the row. Same results from the embedded API and the thin client, two runs.

| Case | 3.1.0: caller is told / stored | Patched: caller is told / stored |
|---|---|---|
| `commit()` | **success** / 0 | `TransactionException` (IGN-TX-16) / 0 |
| `commitAsync()` | **success** / 0 | fails / 0 |
| `runInTransaction` | **success** / 0 | fails / 0 |
| `runInTransactionAsync` | **success** / 0 | fails / 0 |
| SQL `UPDATE`, then `commit()` | **success** / 0 | fails / 0 |
| `put` that waits for another transaction's lock past the timeout, then `commit()` | `put` returns normally, **success** / 0 | `put` still returns normally, commit fails / 0 |
| control: no timeout reached | success / 1 | success / 1 |
| `runInTransaction` with **no options**, closure takes 35 s (embedded) | **success** / 0 | fails / 0 |

### Under contention, with no sleep anywhere

`Lost.java`: 8 threads increment one row with `get` then `put` in a transaction (20 s timeout), retrying on lock conflicts.

| Round | 3.1.0: commits that returned / final value | Patched |
|---|---|---|
| 1 | **75 / 73** | 77 / 77 |
| 2 | **73 / 71** | 78 / 78 |
| 3 | **79 / 78** | 78 / 78 |

In each missing case the log shows two "committed" transactions that read the same value. One of them had waited 23 to 59 s inside `put` for its lock, longer than its timeout; `put` and `commit` both returned normally. `Plain.java` showed the same on its counter (114 commits, value 112; 116, 114). (Totals under 80 are increments that gave up after the probe's retry limit; they are not counted as commits.)

## Cause (read, then confirmed by a patch)

`TransactionExpirationRegistry` calls `rollbackTimeoutExceededAsync`, which sets the transaction's `finishFuture`. `ReadWriteTransactionImpl.finish` returns that future for any later finish, so a later `commit` completes with the rollback's success. The class already records `timeoutExceeded`; operations use it to fail with `TX_ALREADY_FINISHED_WITH_TIMEOUT_ERR`, commit does not.

`patch/fail-commit-after-timeout.py` makes `finish(commit=true)` fail when the transaction was rolled back for its timeout. `patch/run.sh` compiles it in front of the released jar: every row above that lost data now reports the failure, and the counter is exact in three rounds. The patch does not change the `put` that returns normally after the rollback.

## Known upstream

[IGNITE-24233](https://issues.apache.org/jira/browse/IGNITE-24233) "Fail commit on a transaction aborted by Ignite", **open since 2025-01-16**, Major, no fix version. It describes the `commit()` case. Ignite's `ItTxTimeoutOneNodeTest` has the matching assertions commented out with a TODO naming that issue, at tag 3.1.0 and on `main` (read). `finish` on `main` (83b124b70, 2026-04-23) still returns the earlier future (read, not run).

The `Transaction.commit` javadoc says a commit of a completed transaction "has no effect and always succeeds", which permits the first row's answer. `runInTransactionAsync` says that after the timeout "the transaction is rolled back instead"; it does not say the returned future succeeds, and it does. The issue text I read does not mention `runInTransaction`, the thin client, the default timeout, or the waiting `put`. Nothing was filed or commented upstream from this iteration.

## What held

3.1.0, 8 threads. SQL `UPDATE v = v + 1` counter: 120 commits, value 120, three runs. Transfers between 6 accounts with read-only snapshot sums: total kept, 0 wrong snapshots, three runs. Write skew on 15 pairs (4 threads): no pair below zero, two runs. `INSERT` of the same key: one winner per key, every run. Count-then-insert per group (phantom): 30 rows for 30 groups, two runs. Secondary index against table scan under updates: agreed, two runs. `putIfAbsent`: one winner for each of 100 keys, two runs.
Contention is expensive: the read-then-write counter needed 768 to 6110 retried transactions for at most 120 increments, and two `Plain.java` runs of it did not finish within 240 s. Not claimed as a defect.

## async-test-lib

`Ignite3ProbeTest` (`@AsyncTest`, 8 threads), default selection and `detectAll`, same outcome:

| Test | Result |
|---|---|
| control: SQL increments, 80 executions | passed, every increment stored |
| 32 executions, each `runInTransaction` (500 ms timeout) writing its own row for 1.5 s | all 32 returned; **0 rows stored**; the assertion failed as it should |

No detector names the defect, and none was expected to: nothing races.

1.15.0 also printed CompletableFutureCompletionLeakDetector at trust VERDICT over `TransactionInflights$ReadWriteTxContext` futures (3867 in the control, 32 in the slow test): futures Ignite creates per transaction and completes only if a commit has to wait on them (read). This is the behaviour of 1.15.0, which reports every pending future; [#1735](https://github.com/PIsberg/async-test-lib/issues/1735) and [#1741](https://github.com/PIsberg/async-test-lib/issues/1741), closed after the release, restrict it to futures something waits for. Not re-run on `main`. No new async-test-lib defect.

## Not verified

- More than one node, replicas above 1, node failure, persistence engines other than the default.
- Ignite 3 on `main` and Ignite 2.x were not run.
- Whether the `put` that returns after the rollback leaves a lock or a write intent behind. Later transactions on the row proceeded.
- The patch was checked with these probes only, not with Ignite's test suite.
- Linux.

## Also this iteration

- Run the plain probes on JDK 21: `mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt`, then `java <the add-opens in pom.xml> -cp "target/classes;<cp>" com.example.Late` (`Lost`, `Plain`). For the patched runs clone apache/ignite-3 at tag 3.1.0 into `async-findings/src-cache/ignite-3` and run `patch/run.sh Late Lost`.
