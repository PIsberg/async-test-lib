# 82. Apache Paimon 2.1.1: a batch commit that throws "conflicts detected" has already published its rows, so running the job again doubles them (critical)

Build: `org.apache.paimon:paimon-bundle:2.1.1` (latest release on Maven Central, read from its `maven-metadata.xml`, updated 2026-11-25), `hadoop-client-api` and `hadoop-client-runtime` 3.5.0, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13.1, Windows 11, filesystem catalog on local disk. Probe: [`probes/paimon/`](../probes/paimon/). Agent: `fields=true;collections=true;includes=com.example;org.apache.paimon;excludes=org.apache.paimon.codegen`.

Picked for severity: Paimon is the table format of record for Flink and Spark pipelines, and a table that silently holds a job's rows twice is a wrong answer nobody is told about.

## Result

One `BatchTableCommit.commit()` can publish two snapshots: the new files (`APPEND`), then the writer's own compaction (`COMPACT`). If another job committed a compaction of the same files in between, the second one throws `File deletion conflicts detected! Give up committing.` The first is already published. The caller sees a failed commit, runs the job again, and the rows are in the table twice.

### Single threaded, two jobs that prepare before either commits ([`Retry.java`](../probes/paimon/src/main/java/com/example/Retry.java))

Each job writes ten rows of value 1. `sum` is `SUM(v)` over the table.

| Table | Earlier jobs | Sum before | After A commits and B commits | B | Snapshots B made | After B is run again |
|---|---|---|---|---|---|---|
| primary key, `aggregation` / sum, `num-sorted-run.compaction-trigger=2` | 1 | 10 | 30 | threw | `APPEND` | 40, expected 30 |
| append, `bucket=1`, `compaction.min.file-num=2` | 1 | 10 | 30 | threw | `APPEND` | 40, expected 30 |
| primary key, `aggregation` / sum, compaction options at default | 4 | 40 | 60 | threw | `APPEND` | 70, expected 60 |
| append, `bucket=1`, compaction options at default | 4 | 40 | 60 | threw | `APPEND` | 70, expected 60 |

With default options, 1 to 3, 5 and 6 earlier jobs did not throw: it needs both jobs to start a compaction.

### Eight threads, ten batch jobs each, a job run again while its commit throws

Expected sum 800 in every row.

| Run | Compaction options | Commits that threw | Sum |
|---|---|---|---|
| primary key sum table, 6 runs | trigger 2 | 48 to 99 | 1,280 to 1,790 |
| bucketed append table, 6 runs | min file number 2 | 16 to 49 | 960 to 1,290 (rows equal the sum: duplicate rows) |
| `@AsyncTest`, sum table, agent off | default | 62 | 1,420 |
| `@AsyncTest`, sum table, agent on, default detectors | default | 178 | 2,580 |
| `@AsyncTest`, sum table, agent on, `detectAll` | default | 177 | 2,570 |

The same effect shows without any retry. In [`Plain.java`](../probes/paimon/src/main/java/com/example/Plain.java) eight stream writers did not resend a failed commit: 26 commits threw, 1,740 rows were counted as acknowledged, and the table summed to 2,000. Every "failed" commit's data was in it.

## Cause

Read at tag `release-2.1.1`, `FileStoreCommitImpl.commit(ManifestCommittable, boolean)`: `tryCommit` for the appended files with `CommitKind.APPEND`, then a second `tryCommit` with `CommitKind.COMPACT`. Nothing handles a conflict in the second one, so it leaves `commit()` as a failure of the whole call.

Confirmed by patch: [`patch/keep-append-drop-compaction.py`](../probes/paimon/patch/keep-append-drop-compaction.py) drops a conflicting compaction when the first snapshot is already published, and returns. With it, both single-threaded cases no longer throw and all 6 concurrent runs sum to exactly 800 (233 compactions dropped over the whole patched run). It shows the cause. It is not a proposed fix: it ignores the dropped compaction's output files and anything the writer still holds in memory about them.

On `master` at 055fe6021 (2026-12-04) the two calls are still made without handling; the one exception found, `DiscardingCompactChangesProvider`, applies to data evolution tables only. Read, not run.

The documentation ([`concurrency-control.md`](https://github.com/apache/paimon/blob/release-2.1.1/docs/docs/concepts/concurrency-control.md)) says a stale file change is "rejected; the job must recover or recompute them", and that repeated restarts can happen "even though the commit validation protects the table state". For a batch commit the table state has already changed, and recomputing adds it again.

## Upstream search

- [apache/paimon#11693](https://github.com/apache/paimon/issues/11693), opened 2026-12-04, the day of this run, reports the same two-snapshot failure for Spark V2 copy-on-write on a fixed-bucket append table, where one commit conflicts with itself. Its author's [PR #11694](https://github.com/apache/paimon/pull/11694) makes that Spark path write-only; its file list has no core file. So the mechanism is partly known. No report found of the case here: separate batch jobs, primary-key tables, and rows doubled by the rerun.
- [#11102](https://github.com/apache/paimon/pull/11102) (open) is about a streaming restore that loses the second snapshot. [#11624](https://github.com/apache/paimon/issues/11624) asks for a readable conflict message. [#2164](https://github.com/apache/paimon/issues/2164) is an old Spark overwrite conflict.
- Searched the GitHub tracker only, not the mailing lists.
- Reported upstream on 2026-12-06 as [apache/paimon#11719](https://github.com/apache/paimon/issues/11719), linking #11693; see [the upstream reports list](../upstream-reports.md).

## What held

| Scenario | Result |
|---|---|
| append table, 8 stream writers | 2,000 of 2,000 |
| primary key sum table, 8 write-only stream writers | exact |
| same, plus a dedicated compactor (160 compactions) | exact |
| same, plus snapshot expiry down to 2 to 3 snapshots | 6 commits failed on an expired snapshot; sum equals the 1,940 acknowledged |
| streaming API, conflicting commits recovered with `filterAndCommit` | 800 of 800 with 13 commits thrown; 800 of 800 under `@AsyncTest` with 28 thrown, three times |

The `filterAndCommit` rows are the control: the same conflicts, no duplicate, because the replay skips an identifier that already has a snapshot. `BatchTableCommit` has no such call.

A sixth scenario in `Plain.java`, a dedicated compactor on an unbucketed append table, tested nothing: the harness asked for a compaction that table type refuses (211 of 211).

## async-test-lib

**New defect, filed as [#1833](https://github.com/PIsberg/async-test-lib/issues/1833) (P1).** The first `@AsyncTest` run failed every table operation with `ClassNotFoundException: se.deversity.asynctest.AgentConstructionHooks`. Paimon loads its code generator through a loader that hides the application class path, and the agent wove it anyway. Reduced to [`isolated/`](../probes/paimon/isolated/): a class with a getter, loaded by a platform-parented `URLClassLoader`, throws `NoClassDefFoundError` with the agent attached and no options at all. Same on main at 20e0dda34. `excludes=` for the isolated package works around it, and the runs above use it.

**What found the Paimon problem** was the exact-count assertion after the `@AsyncTest` bodies. No detector reported it, and none is built to: every thread did what the API asks.

| Run | Time | Findings |
|---|---|---|
| agent off | 16.9 s | not applicable |
| agent on, default detectors | 562.6 s | none |
| agent on, `detectAll` | 631.7 s | 1 VERDICT, 1 PROMPT, 3 FACT |

The slowdown is about 33 times. The telemetry drain thread was in `AtomicityValidator` in all 4 jstack samples of the `detectAll` run; added to [#1637](https://github.com/PIsberg/async-test-lib/issues/1637), cause not established. The slower commits also conflict more often, which fits the larger sum with the agent on.

The VERDICT is a get-then-put on the codec cache in Paimon's shaded Parquet; the source of that class was not read, so whether the repeated fill is harmless is not established. The PROMPT is a `ReentrantLock` held for 5.6 s during a run this slow. The FACTs are pinned virtual threads.

## Running it

```
cd async-findings/probes/paimon
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
java -cp "target/classes;$(cat target/cp.txt)" com.example.Retry
java -cp "target/classes;$(cat target/cp.txt)" com.example.Plain
bash patch/run.sh <paimon checkout at release-2.1.1>
bash isolated/run.sh
mvn test
```

`mvn test` fails on `everyBatchJobIsThereOnce` while the Paimon behaviour stands, and takes about 10 minutes with the agent.

## Not verified

- Spark and Flink batch jobs. A Flink or Spark retry of a failed batch write is expected to land here; neither engine was run.
- Object stores, Hive, JDBC and REST catalogs.
- `master` (read only).
- How often two production batch jobs both compact the same files.
- A `deduplicate` primary-key table: a rerun there should replace the same keys rather than add to them. Not run.
- JDKs other than 21.

## Also this iteration

- Filed [#1833](https://github.com/PIsberg/async-test-lib/issues/1833) and added a measurement to [#1637](https://github.com/PIsberg/async-test-lib/issues/1637).
