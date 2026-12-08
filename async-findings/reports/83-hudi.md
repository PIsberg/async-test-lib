# 83. Apache Hudi 1.2.1: with several writers, `commit()` throws after the data is committed, so a rerun duplicates the rows (critical)

Build: `org.apache.hudi:hudi-java-client:1.2.1` (latest release on Maven Central, read from its `maven-metadata.xml`, updated 2026-10-17), `hadoop-client-api` and `hadoop-client-runtime` 3.5.0, `parquet-avro` 1.18.2 and `avro` 1.11.4 (the version Hudi's parent POM names; for Parquet it names 1.13.1, which has two published advisories, [GHSA-2c59-37c4-qrx5](https://github.com/advisories/GHSA-2c59-37c4-qrx5) and [GHSA-53wx-pr6q-m3j5](https://github.com/advisories/GHSA-53wx-pr6q-m3j5), so the latest release is used), `kryo-shaded` 4.0.3, async-test-lib and async-test-agent 1.15.0 from Maven Central. Temurin JDK 21.0.12.1 on Linux (WSL2, Ubuntu 22.04), local file system; Hadoop's local file system needs `winutils.exe` on Windows. Probe: [`probes/hudi/`](../probes/hudi/). Agent: `fields=true;collections=true;includes=com.example;org.apache.hudi`.

Picked for severity: Hudi tables hold ingestion pipelines' only copy, and a row stored twice is a wrong answer in every sum over it.

## Result

Copy-on-write table, optimistic concurrency control with `InProcessLockProvider` and lazy cleaning of failed writes, as multi-writing requires. **Every writer has its own partition**, so no two writers ever touch the same file group. Writes still throw, and every write that threw had already committed.

### Four writers, 30 writes each of two new keys; a write that throws is run again ([`Retry.java`](../probes/hudi/src/main/java/com/example/Retry.java))

244 distinct keys are written in every four-writer run.

| Operation and retention | Writes that threw | Of those, already in the table | Rows in table |
|---|---|---|---|
| `insert`, all other options default | 16, 12 | 16, 12 | 276, 268 |
| `upsert`, all other options default | 21, 16 | 21, 16 | 244, 244 (the key hides the rerun) |
| `insert`, 2 commits retained | 12, 13 | 12, 13 | 268, 270 |
| `insert`, 2 retained, `hoodie.write.can.ignore.post.commit.failures=true` | 0, 0 | | 244, 244 |
| `insert`, 2 retained, one writer (61 keys) | 0 | | 61 |

No key was missing in any run.

### `@AsyncTest`, eight writers, 160 insert jobs, defaults ([`HudiProbeTest.java`](../probes/hudi/src/test/java/com/example/HudiProbeTest.java))

328 distinct keys. The assertion after the bodies counts rows.

| Agent | Writes that threw | Rows in table | Wall time of the run |
|---|---|---|---|
| off | 137 | 602 | 58 s |
| on, default detectors | 130 | 588 | 115 s |
| on, `detectAll` | 110 | 548 | 137 s |

In each, extra rows are twice the writes that threw: two keys per write, every one of them committed.

The exception:

```
HoodieIOException: Failed to create immutable file .../.hoodie/timeline/<instant>.clean.inflight
  at ...CleanActionExecutor.runPendingClean
  at ...BaseHoodieWriteClient.autoCleanOnCommit
  at ...BaseHoodieWriteClient.mayBeCleanAndArchive
  at ...BaseHoodieWriteClient.commitStats
  at ...HoodieJavaWriteClient.commit
Caused by: org.apache.hadoop.fs.FileAlreadyExistsException
```

## Cause

Read at tag `release-1.2.1`:

1. `BaseHoodieWriteClient.commitStats` completes the instant, then runs cleaning and archiving inside `commit()`. An exception from them is rethrown unless `hoodie.write.can.ignore.post.commit.failures` is set; its default is `false`.
2. After a commit, every writer picks up any pending clean. Two that find the same one both try to move it from requested to inflight, outside the transaction lock, and one fails on the existing file.
3. `CleanActionExecutor.checkIfOtherWriterCommitted` forgives the loser only if the winner has already **completed** the clean. While the winner is still cleaning, the loser throws.

Confirmed by patch: [`patch/leave-clean-to-other-writer.py`](../probes/hudi/patch/leave-clean-to-other-writer.py) lets the loser return when the failure is that file. With it, all 9 runs of `Retry` had no write that threw and exactly one row per key, and the patched branch was taken 265 times. It shows the cause; it is not a proposed fix, since it leaves a clean that nobody finishes if the winner dies, which the next writer would then have to pick up.

`master` at 70ad3825f (2026-12-04) has the same `checkIfOtherWriterCommitted` and the same rethrow. Read, not run.

### A second route to the same result

With a clustering service beside four writers and 2 commits retained ([`Services.java`](../probes/hudi/src/main/java/com/example/Services.java)), 17 writes threw `HoodieRollbackException: ... Could not delete instant` from the same post-commit clean, which also rolls back failed writes. Their keys were in the table. The patch above does not touch this route, and it was run once.

## Upstream search

- [apache/hudi#16187](https://github.com/apache/hudi/issues/16187), "Concurrent cleaner commit same instance conflict", is this race. It was closed as resolved on 2026-06-25, pointing to [PR #9468](https://github.com/apache/hudi/pull/9468) of 2023, and asks to be reopened if it still reproduces. That PR added `checkIfOtherWriterCommitted` and says "No writers will fail in this scenario now". On 1.2.1 they do.
- That a failure after the commit makes a caller write the data again is known: [#20315](https://github.com/apache/hudi/issues/20315) and [#20316](https://github.com/apache/hudi/pull/20316) fix it for the Kafka Connect sink (merged 2026-10-14; the 1.2.1 sources do not have it), [#20677](https://github.com/apache/hudi/pull/20677) for a Spark streaming retry loop. [#18196](https://github.com/apache/hudi/pull/18196) added the opt-in flag.
- No issue found saying the 2023 fix is incomplete. Searched the GitHub tracker only.
- Reported upstream on 2026-12-06 as [apache/hudi#21119](https://github.com/apache/hudi/issues/21119), linking #16187; see [the upstream reports list](../upstream-reports.md).

## What held

| Scenario | Result |
|---|---|
| one writer, 15 upsert commits | exact |
| 4 writers upserting their own keys in one shared file group | 44 of 60 commits rejected as conflicts; no acknowledged value lost or duplicated |
| 4 writers adding new keys | 44 of 60 rejected; no acknowledged key lost |
| writers with their own partitions beside clean and archive | no acknowledged key lost (13 of 80 commits threw, all committed) |
| writers beside a clustering service | no acknowledged key lost |
| merge-on-read writers beside a compaction service, final compaction | no acknowledged key lost (1 of 80 threw, and had committed) |

## async-test-lib

**What found it** was the exact-count assertion after the `@AsyncTest` bodies, with and without the agent.

Detectors: with default detectors the agent reported two FACTs, both `InterruptMonitor` and both true in the source: `RetryHelper.start` catches `InterruptedException` with the comment "ignore InterruptedException here", and `ConfigUtils.fetchConfigs` logs "Interrupted while waiting" and goes on without restoring the flag. `detectAll` added only pinned virtual threads, which the probe causes itself by holding a monitor per partition, so they say nothing about Hudi. No detector reported the race: it is between files on disk.

No new async-test-lib defect.

## Running it

```
cd async-findings/probes/hudi        # Git Bash on Windows; run the classes on Linux
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
./run-wsl.sh <java> Retry
./run-wsl.sh <java> Plain
./run-wsl.sh <java> Services
bash patch/run.sh <hudi checkout at release-1.2.1> <lombok 1.18.48 jar>
mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
./run-test-wsl.sh <java> on          # or off
```

`run-wsl.sh` is called from inside WSL; `patch/run.sh` calls it from Git Bash. The `@AsyncTest` assertion fails while the behaviour stands.

## Not verified

- Spark, Flink, Hudi Streamer and Kafka Connect writers. They use the same cleaning executor, but none was run.
- Writers in separate processes with an external lock provider. The transition that fails is outside the lock in the code, which is a reading.
- HDFS and object stores. The loser fails because the local file system refuses to create an existing file; a store that overwrites would behave differently.
- `master` (read only).
- How often this happens at a production commit rate. Here writers commit back to back.
- A separate log line, `Could not read commit details ... .commit does not exist` from `JavaUpsertPartitioner`, appeared 12 times in one run of `Retry` and was caught by Hudi. Not examined.

## Also this iteration

- #1833, filed in iteration 82, did not affect this probe.
