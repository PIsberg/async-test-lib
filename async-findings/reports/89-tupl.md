# 89. Cojen Tupl 1.9.1: a rolled back transaction can replace a record with internal bytes, and the database can stop opening (critical)

Build: `org.cojen:tupl:1.9.1` (latest on Maven Central, read from `maven-metadata.xml`), `cojen-maker:2.9.1` and `cojen-dirmi:2.4.5` (tupl declares open ranges), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 25.0.5.1, Windows 11. Probe: [`probes/tupl/`](../probes/tupl/). Agent: `includes=com.example;org.cojen.tupl`, default options, then `fields=true;collections=true`, then `detectAll = true`.

Picked for severity: an embedded transactional database, where a wrong rollback or a wrong recovery is lost data.

## Result

| # | Severity | Defect | Needs | Cause |
|---|---|---|---|---|
| 1 | **Critical** | A record is silently replaced by Tupl's internal large-value descriptor, persisted | one thread, one rolled back transaction (deterministic); also concurrent plain commits | confirmed by a one-condition patch |
| 2 | **High** | `Database.open` never returns, on every attempt, after a normal `close()` | a checkpoint (automatic by default) during a rollback; one writer thread | confirmed by patch |
| 3 | **High** | A restored online snapshot is corrupt or truncated | `compactFile` running with writers while the snapshot is taken | not found |

### 1. A record replaced by internal bytes

`Undone` stores a large value, then in one transaction stores a short value under the same key, deletes the key, and rolls back. It tries every short length from 1 to 200 on a new record. Exactly one length per large size breaks:

| large value | short length that breaks it | record after the rollback |
|---|---|---|
| 8,192 bytes | 15 | 79 bytes |
| 35,315 bytes | 57 | 121 bytes |
| 81,920 bytes | 125 | 125 bytes |
| 4,194,304 bytes | 11 | 75 bytes |

The breaking length is the length of the large value's descriptor (flags, length, page pointers). The record afterwards holds the descriptor as if it were the value, and when the descriptor is 64 bytes or shorter, 64 bytes of whatever follows it in the page as well. The wrong content survives `checkpoint`, `close` and `open`. In `Undone`, `Database.verify` returns true; in `Neighbours`, with other records around the damaged one, it returns false (the 20 other records still read correctly after a delete of the damaged key and eight stores next to it).

It does not need a rollback under concurrency. `Undo` gives 8 threads 40 keys each, so no two threads share a record, and checks each thread's keys against what it wrote (automatic checkpoints off, 30 percent of values large, 40 s per run, 30 s with one thread):

| | 30% of transactions rolled back | no rollbacks |
|---|---|---|
| 1.9.1 | 3 of 6 runs read wrong content | 1 of 6 |
| with `patch/short_header.py` | 0 of 6 | 0 of 6 |
| 1.9.1, one thread (`keys=40` or `320`, up to 940,000 commits a run) | not run | 0 of 8 |

The failures read as, for example, `expected 35315 bytes of -13, found 121 bytes starting [0, -13, -119, ...]`. In the mixed workload `Bank` (shared accounts, 8 writers) the same damage went on to `CorruptDatabaseException: Illegal child id: 0`, `LargeKeyException: Key is too large: 16131858542891098079`, a damaged value, and a `null` for an account that is never deleted: 4 of 27 runs of 40 s with 30% large values, none of 6 without rollbacks, and 0 of 10 with both patches. In the first version of the @AsyncTest probe both tests used one index: after the rolled back delete failed, the next test failed in all 8 threads with `LargeKeyException` (seen once; the committed probe uses separate indexes).

### 2. `open` never returns

`Rollback`: one writer thread changes 8 records in transactions, the main thread calls `checkpoint()` once, the writer is stopped between transactions, the database is closed normally and opened again.

| | rounds | opened | `open` not returned after 10 s |
|---|---|---|---|
| every second transaction rolled back | 69 | 58 | 11 |
| every transaction committed | 100 | 100 | 0 |
| rollbacks, with `patch/rollback_lock.py` | 100 | 100 | 0 |

No explicit `checkpoint()` is needed: `Bank` with one writer, 30% rollbacks and only the automatic checkpoints hung on reopen in 2 of 10 runs of 8 s. A database saved from a hung run hung again on 3 of 3 later opens (one of them with `maxReplicaThreads(0)`), each time still waiting at 30 s in `ReplEngine.txnStore` then `Lock.tryLockUpgradable`, an untimed wait. Content that was correct before `close()` is then unreachable through the API.

### 3. Online snapshots under compaction

`Bank` takes a snapshot with `beginSnapshot().writeTo`, restores it with `Database.restoreFromSnapshot` and checks it, in a loop. The restored database fails with `CorruptDatabaseException: Mismatched page count: 36 != 35` from the free list scan, or `EOFException: Attempt to read past end of file`. The source database stayed correct. Runs of 45 s:

| threads besides the snapshot thread | build | runs with a bad snapshot | snapshots restored |
|---|---|---|---|
| 8 writers, checkpoint, compaction, scan | 1.9.1 | 6 of 6 | 1 to 235 per run before it |
| the same | both patches | 5 of 6 | one run clean with 513 |
| 8 writers, checkpoint, scan, **no compaction** | both patches | 0 of 7 | 3,428 |
| 8 writers, compaction | both patches | 1 of 5 | |
| compaction, no writers | both patches | 0 of 5 | 2,882 |

So the two patches do not fix it. Runs of 1.9.1 without compaction also produced bad snapshots twice, after 1,472 and 434 good ones; those may be defect 1 damaging the source, which was not checked.

## Cause

**1, confirmed by patch.** `Node.updateLeafValue` (1.9.1 line 3592) copies a new value of exactly the old length in place and, for a large value, ORs the fragmented bit into the old value header. A plain value of 1 to 127 bytes has a one byte header, where `0x40` is part of the length. So the record is never marked as large, and its length grows by 64 if it was 64 or less. The rollback path reaches it through `FragmentedTrash.remove` then `BTreeCursor.storeFragmented` when an earlier undo step has just put back a short value of the descriptor's length. [`patch/short_header.py`](../probes/tupl/patch/short_header.py) sends that case down the path that allocates a new entry. The commit path without rollback is read, not traced: `splitLeafAndCreateEntry` then `storeIntoSplitLeaf` calls `updateLeafValue` with a descriptor for an existing plain entry. Why one thread did not hit it that way is not understood.

**2, confirmed by patch.** `LocalTransaction.doRollbackAll` (line 685) writes the rollback record to the redo log, then undoes, then unregisters the undo log, without holding the commit lock across the three. A checkpoint in between starts a new redo log after the rollback record and still stores the undo log as unfinished. Recovery loads it as a live transaction that holds its locks, replays later transactions that need the same keys, and waits for them forever. Seen in the saved database with `debugOpen` and `traceRedo`: `Recovered transaction undo log: txnId=3159421, ... committed=false`, and no other line for that id in 33,272 lines of trace. [`patch/rollback_lock.py`](../probes/tupl/patch/rollback_lock.py) holds the commit lock, shared, over the whole of it. It is a candidate: its cost for a long rollback, which would delay checkpoints, was not measured.

**3, not found.**

`master` (`0ebf553`, 2026-12-05) has the same `Node.java` as 1.9.1 and the same `doRollbackAll`. Read, not built.

## Upstream search

`cojen/TuplDB` issues, 2026-12-05, queries: hang recovery, checkpoint rollback, redo replay deadlock, open hangs, snapshot corrupt, fragmented rollback, fragmented corrupt, undo corrupt. Nothing matching. The changelog on `master` was searched for rollback and checkpoint: nothing matching. Nothing was filed upstream in this iteration. Defect 1 was reported upstream on 2026-12-06 as [cojen/TuplDB#126](https://github.com/cojen/TuplDB/issues/126), which mentions defects 2 and 3 and offers to file them; see [the upstream reports list](../upstream-reports.md).

## What held

- `Bank` with no rollbacks on purpose and no compaction (6 runs of 40 s, 750,000 to 890,000 commits each, 30% large values): the total was kept and the database reopened.
- Without rollbacks, `Rollback` reopened 100 of 100 times with the last committed content.
- Online snapshots without compaction (patched build), and with compaction on an idle database.
- 16,586 random single-threaded transaction lists reopened with the committed content. They missed all three: their value lengths never lined up with a descriptor, and their checkpoints ran on the same thread.

## async-test-lib

| run | outcome |
|---|---|
| agent off | `rolledBackDeleteOfALargeValue` fails in 4 of 4 threads (`expected: <35315> but was: <121>`); `ownKeysWithRollbacks` passed in one run and failed in the shared-index run above |
| default agent, twice | same failure; `ownKeysWithRollbacks` passed (120,000 transactions); `AtomicityValidator` prompts on `PageQueue.set`, `Lock.ghostFrame`, `UndoLog.activeIndexId` |
| `fields=true;collections=true` | same failure; `ownKeysWithRollbacks` timed out at 1,627 of 3,000 rounds and the test case took 660 s for a 240 s budget; prompts on cursor frame and cache list fields |
| `detectAll = true` | same failure; only `AtomicityValidator` reported |

The assertions in the test found defect 1. No detector report points at any of the three.

- **#1865 [P2]** (new): with `fields=true;collections=true` the analysis after a timeout is quadratic. 60 s budget: about 35 s more. 240 s budget: about 420 s more. Two thread dumps show `AtomicityValidator.confirmedLater`.
- **#1866 [P3]** (new): without `collections=true`, a setter called only under a `ReentrantLock` or in a `synchronized` block is reported as "written by 8 threads with no lock". `SetterUnderLockTest` is the control. `PageQueue.set` is such a case (called under a `ReentrantLock`; read). The guards of the other two setters were not traced.

## Running it

```bash
cd async-findings/probes/tupl                     # JAVA_HOME must be a JDK 25
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java"; N=--enable-native-access=ALL-UNNAMED
CP="target/classes;$(cat target/cp.txt)"          # ':' instead of ';' on Linux
"$J" $N -cp "$CP" com.example.Undone                   # 1, deterministic
"$J" $N -cp "$CP" com.example.Neighbours               # 1, with records around it
"$J" $N -cp "$CP" com.example.Undo                     # 1, concurrent; -Dabort=0; repeat, about half the runs fail
"$J" $N -cp "$CP" com.example.Rollback                 # 2; -Dabort=false is the control
"$J" $N -cp "$CP" com.example.Bank                     # 3, and the mixed workload; -Dwriters= -Dabort= -Dfrag= -Dcompact= ...
"$J" $N -Ddebug=true -cp "$CP" com.example.Reopen DIR  # redo trace of a database directory Bank left
# patches: unzip the 1.9.1 sources jar into SRC, then
#   python -I patch/short_header.py  SRC/org/cojen/tupl/core/Node.java             target/patch-src
#   python -I patch/rollback_lock.py SRC/org/cojen/tupl/core/LocalTransaction.java target/patch-src
#   javac --release 25 -proc:none -cp "$(cat target/cp.txt)" -d target/patch-classes target/patch-src/*.java
#   and put target/patch-classes first on the class path
mvn test -Dprobe.agent=                           # @AsyncTest, agent off; plain mvn test for default agent options
```

`mvn test` fails on purpose in `rolledBackDeleteOfALargeValue`. `Undone` and `Neighbours` leave temporary databases; `Rollback` keeps the hung ones under `target/rollback`.

## Not verified

- Linux and macOS.
- Releases before 1.9.1; `master` was read, not built.
- Replicated databases, which have their own recovery path.
- A process killed instead of closed, and `DurabilityMode.SYNC` under defects 2 and 3.
- Whether a database that hangs in recovery can be repaired by other means.
- Whether either patch passes Tupl's own tests.
- Defect 3 beyond the table: no cause, and no repro that fails every time.

## Upstream

Defect 2 reported upstream on 2026-12-07 as [cojen/TuplDB#127](https://github.com/cojen/TuplDB/issues/127) with `CheckpointDuringRollbackProbeTest`; see [the upstream reports list](../upstream-reports.md).
