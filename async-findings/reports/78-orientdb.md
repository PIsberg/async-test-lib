# OrientDB 3.2.58: a commit that updates a deleted record succeeds, and leaves edges to deleted vertices (high)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. com.orientechnologies:orientdb-core **3.2.58** (latest in Maven Central metadata and the latest GitHub release, read 2026-12-04), embedded, `plocal` and `memory` storage. slf4j-simple 2.0.20. JDK **21.0.13.1** (see "Also this iteration" for why not 27), Windows 11. Probe `orientdb/`, agent `fields=true;collections=true`, `includes=com.example;com.orientechnologies`, license mock mode.

Picked for severity: a database that reports a transaction committed and drops part of it, or breaks its own graph, is data loss and corruption.

## A write to a record that was deleted meanwhile is accepted and discarded [high]

`Interleave.java` (no async-test-lib, no threads): two sessions on one thread, steps in a fixed order. Both transactions begin and load; the first deletes the record and commits; then the second commits. Same results on `plocal` and `memory`:

| The second transaction | 3.2.58 | 3.2.58 patched |
|---|---|---|
| updates the record | **committed**, the update is gone | refused, `OConcurrentModificationException` |
| updates it and inserts a log record | **committed**, the log record exists, the update is gone | refused, no log record |
| deletes it too | committed | committed |
| control: first transaction updated instead of deleting | refused | refused |

So optimistic concurrency catches update against update, and not delete against update. The second case breaks atomicity: half of the transaction is stored. Saving outside an explicit transaction behaves the same way (`After.java`): `save()` of a record another session deleted returns normally.

### In a graph: edges that point at nothing

Adding an edge updates both vertices, so the same hole applies.

| Order | Result |
|---|---|
| edge commits, then delete | delete refused (correct) |
| delete commits, then edge (both had loaded first) | **both commit**; the edge exists, its `in` vertex does not |

With threads (`Plain.java`, scenario `deleteVsEdge`: one thread deletes 200 vertices while another links a hub to each, with conflict retries), three runs per storage:

| | dangling edges per run | every edge record left was dangling |
|---|---|---|
| `plocal` | 157, 122, 133 | yes |
| `memory` | 161, 128, 148 | yes |
| patched, both storages | 0 in all 6 | |

What a dangling edge does afterwards (`After.java`, `plocal`): it survives closing and reopening the database. `select count(*) from IE` counts it and `hub.out('IE').size()` is 1, while `select expand(out('IE'))`, `select expand(in) from IE` and a `MATCH` over it return no rows. Nothing reports an error. Deleting the hub removes it.

### Cause (read, then verified by patch)

`OAbstractPaginatedStorage.doUpdateRecord` starts with:

```java
if (!checkForRecordValidity(ppos)) {
  final int recordVersion = -1;
  ...
  return new OStorageOperationResult<>(recordVersion);
}
```

The record is gone, so it returns before the version check. The `UPDATED` branch of the commit stores that `-1` as the new version and goes on. `orientdb/patch/refuse-update-of-deleted-record.py` adds a throw there; compiled over the released jar, it gave the "patched" results above and left every other scenario unchanged. `develop` (492063a, 2026-12-02) has the same early return and the same unchecked caller (read, not run).

Upstream search (issues and pull requests for deleted-record updates, concurrent delete and edge creation, `checkForRecordValidity`): no open report of this found. [#8608](https://github.com/orientechnologies/orientdb/issues/8608), "Phantom edges appeared in concurrent update", was closed with a fix announced for 3.0.10 in 2018; whether it was the same path was not checked.

Reported upstream on 2026-12-07 as [orientechnologies/orientdb#11059](https://github.com/orientechnologies/orientdb/issues/11059), see [the upstream reports list](../upstream-reports.md).

## What held

Three runs on each storage, 8 threads, each with its own pooled session:

| Scenario | Result |
|---|---|
| read, add one, commit, retry on conflict (200 per thread) | 1600 of 1600 |
| `update ... set v = v + 1` with retry | 1600 of 1600 |
| 200 keys, 8 threads inserting each into a unique index | 200 accepted, 1400 refused, no duplicates |
| `update ... upsert` on 20 keys | the sum equals the successful calls; some calls get `ORecordDuplicatedException`, which is not a retryable type |
| 800 edges added to one hub | all present on both ends |
| transfers between 10 accounts | total unchanged |
| `ORDERED` and `CACHED` sequences, 2400 values each | all distinct |
| 4000 inserts with a non-unique index | count and index agree; on `plocal` also after reopen |

## async-test-lib

`OrientDbProbeTest`, `@AsyncTest` with 8 threads, one `plocal` database:

| Test | Result |
|---|---|
| counter increments with retry (control) | passed |
| of every pair of executions, one deletes a vertex while the other links to it | the check afterwards failed: 84 of 84 edge records dangling (91 of 91 with `-Dasync-test.detectAll=true`) |

The `@AsyncTest` bodies themselves pass, because every commit they make is reported successful; a plain `@Test` that reads the graph afterwards catches the damage.

Detectors, default selection (12 of 149):

- **InterruptMonitor, FACT**: `CASDiskWriteAheadLog.log:952` catches `InterruptedException` and neither rethrows nor restores the flag. The source agrees (read): the loop that waits for room in the write-ahead log queue logs it and keeps waiting. The report is about the handler; the probe interrupted nothing. [low]
- AtomicityValidator, PROMPT: compound access on write-ahead log record fields and `OModifiableLong.value`. Not triaged.

With all detectors, InterruptSwallowingDetector reports the same line, and AtomicNonAtomicUpdateDetector adds prompts that were not triaged. Nothing points at the commit defect, which is a missing check on a correctly locked path. No new async-test-lib defect.

## Not verified

- The server and remote protocol. The cause is in the storage class they share, but no server was run.
- `develop` was read, not built.
- Tree-based edge lists (more than 40 edges on a vertex) were exercised only in the "800 edges" scenario, not against deletion.
- Releases before 3.2.58.

## Also this iteration

- **OrientDB 3.2.58 does not start on JDK 25 or 27**: `new OrientDB(...)` throws `NoSuchMethodError: sun.misc.Unsafe.ensureClassInitialized` from the bundled GraalVM Truffle 21.3.5, reached through `OScriptManager`. It starts on 21. JDK 22 to 24 were not tried. No upstream issue naming that method was found.
