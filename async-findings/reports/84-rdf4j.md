# 84. Eclipse RDF4J 6.1.0: `LmdbStore` cannot reopen what it wrote and can hang a commit forever, `MemoryStore` and `NativeStore` break isolation, and the 6.2.0 pre-releases lose `SERIALIZABLE` updates (critical)

Build: `org.eclipse.rdf4j` `rdf4j-repository-sail`, `rdf4j-sail-memory`, `rdf4j-sail-nativerdf`, `rdf4j-sail-lmdb` and `rdf4j-shacl` **6.1.0** (latest stable on Maven Central, read from its `maven-metadata.xml`; the newer entries are 6.2.0 milestones), compared with 6.0.0, 6.0.1, 6.2.0-M1 to M4 and the snapshot `6.2.0-20261204.184626-59`. async-test-lib and async-test-agent 1.15.0 from Maven Central. JDK 25.0.5.1 (RDF4J 6 requires Java 25), Windows 11; a Linux check on WSL2 Ubuntu 22.04 with Temurin 25.0.5.1. Probe: [`probes/rdf4j/`](../probes/rdf4j/). Agent: `fields=true;collections=true;includes=com.example;org.eclipse.rdf4j`.

Picked for severity: RDF4J is a database. `NativeStore` and `LmdbStore` hold the only copy of the data, and `SERIALIZABLE` is what an application relies on to keep a name unique or a counter right.

## Result

| # | Finding | Versions seen | Platforms |
|---|---|---|---|
| 1 | An `LmdbStore` written with the default configuration cannot be opened again | 6.0.0, 6.0.1, 6.1.0, 6.2.0-M1 | Windows; 6.1.0 also Linux |
| 2 | An `LmdbStore` commit never returns after removals made on two threads, one after the other | 6.0.1, 6.1.0, 6.2.0-M1 | Windows; not reproduced on Linux |
| 3 | After a bulk load, the next `LmdbStore` commit takes 30 s, or never returns in a JVM that is using virtual threads | 6.0.1, 6.1.0, 6.2.0-M1 | Windows; not reproduced on Linux |
| 4 | `MemoryStore` lets two `SERIALIZABLE` transactions both claim one name; `NativeStore` snapshot readers see the old and the new value at once | 6.1.0 and 6.2.0-M1 | Windows |
| 5 | `NativeStore` and `LmdbStore` lose `SERIALIZABLE` increments in the unreleased 6.2.0 | native: M2, M3, M4, snapshot; LMDB: M4, snapshot | Windows |

### 1. `LmdbStore` cannot reopen its own store ([`Reopen.java`](../probes/rdf4j/src/main/java/com/example/Reopen.java), [`reopen.sh`](../probes/rdf4j/reopen.sh))

One thread: add one statement, shut the repository down, open the same directory.

```
SailException: triple-indexes missing in store.properties file
```

| `LmdbStoreConfig` | `store.properties` after shutdown | Reopen, 6.0.0, 6.0.1, 6.1.0, 6.2.0-M1 | Reopen, 6.2.0-M2, M4, snapshot |
|---|---|---|---|
| default | `triple-indexes=spoc,posc`, no usable triple-term key | **fails** | works |
| triple term indexes set | both keys | **fails** | works |
| triple indexes set | no file written | works | works |
| both set | no file written | works | works |

A store written by 6.0.0 or 6.0.1 with defaults also fails to open under 6.1.0. Stores written by 6.0.1 or 6.1.0 with defaults opened under 6.2.0-M4. On 6.1.0, one was recovered by adding `triple-term-indexes=spoc,cspo` to `store.properties` and setting both index options. The repository template (`config/lmdb.ttl`) sets `tripleIndexes`, so repositories created from it should take the working row; read, the server was not run.

### 2. Two removals on two threads, one after the other ([`Hang2.java`](../probes/rdf4j/src/main/java/com/example/Hang2.java))

Nothing runs concurrently. Step 1 removes one statement whose terms are all still used elsewhere. Step 2 removes 30,000 statements.

| Version | Both steps on one thread | Step 2 on another thread |
|---|---|---|
| 6.0.1, 6.1.0, 6.2.0-M1 | commits in 476 to 507 ms | **no commit after 100 s** |
| 6.2.0-M4, snapshot | commits | commits in 196 to 251 ms |
| 6.1.0 with both patches | commits in 497 ms | commits in 288 ms |
| 6.1.0, Linux | commits in 516 ms | commits in 313 ms |

The stuck thread, every time:

```
org.lwjgl.util.lmdb.LMDB.nmdb_txn_begin(Native Method)
org.eclipse.rdf4j.sail.lmdb.PersistentSetFactory.ensureResize(PersistentSetFactory.java:121)
org.eclipse.rdf4j.sail.lmdb.PersistentSet.add(PersistentSet.java:102)
org.eclipse.rdf4j.sail.lmdb.LmdbSailStore$LmdbSailSink.lambda$removeStatements$0(LmdbSailStore.java:1479)
```

It holds the `SailSourceBranch` lock, so every later reader and writer queues behind it. Eight threads doing `SERIALIZABLE` increments on 6.1.0 ran into it, with platform threads and with virtual threads.

### 3. The commit after a bulk load ([`Hang.java`](../probes/rdf4j/src/main/java/com/example/Hang.java))

One thread loads 30,000 statements and commits; another then removes one statement.

| Run | Time until the removal commits |
|---|---|
| 6.1.0 | 30,057 ms, 27 ms, 30,285 ms |
| 6.0.1 | 65 ms, 30,245 ms, 30,254 ms |
| 6.2.0-M1 | 30,075 ms, 30,282 ms, 30,057 ms |
| 6.0.1, 6.1.0, M1, with 64 unrelated virtual threads sleeping 50 ms in a loop | **not committed after 100 s** |
| 6.1.0, `-Djdk.virtualThreadScheduler.parallelism=1 -Djdk.virtualThreadScheduler.maxPoolSize=1` | 56, 33, 25 ms |
| 6.1.0 with [`platform-ingest-thread.py`](../probes/rdf4j/patch/platform-ingest-thread.py) | 64, 28, 15 ms; busy: 63, 32, 31 ms |
| 6.2.0-M4, snapshot | 3 to 67 ms, busy or not |
| 6.1.0 `NativeStore` | 7, 4, 4 ms |
| 6.1.0, Linux | 21 to 113 ms, busy or not |

### 4. Isolation in 6.1.0

[`Serial.java`](../probes/rdf4j/src/main/java/com/example/Serial.java): 8 threads, 50 operations each, `SERIALIZABLE`, a transaction that throws is run again. "Unique" scenarios: each round all threads claim the same new subject and add an owner only when it has none. Names, of 50, that ended with more than one owner, three runs:

| Check inside the transaction | `MemoryStore` | `NativeStore` | `LmdbStore` (patched) |
|---|---|---|---|
| `hasStatement` | **18, 18, 12** | 0, 0, 0 | 0, 0, 0 |
| `ASK` | **2, 4, 2** (up to 5 owners) | 0, 0, 0 | 0, 0, 0 |
| `SELECT (COUNT(*) ...)` | **4, 5, 2** | 0, 0, 0 | 0, 0, 0 |
| `INSERT ... WHERE FILTER NOT EXISTS` | **2, 0, 0** | 0, 0, 0 | 0, 0, 0 |
| `size(context)` | 0, 0, 0 | 0, 0, 0 | 0, 0, 0 |

The counter scenarios on `MemoryStore` ended at 400 in most runs and at 394 and 399 in some: a commit that returned was lost. Some transactions also read no value at all for a counter that always has exactly one (45 of 394 throws in the first run) and failed in the probe before committing. A single-threaded interleaving of two `SERIALIZABLE` connections is rejected correctly, so the window needs concurrency.

`LmdbStore` on 6.1.0 only gets through this workload with the two patches, because of finding 2; its counters then fail to reopen, which is finding 1.

[`Visible.java`](../probes/rdf4j/src/main/java/com/example/Visible.java): one writer replaces a single value, remove and add in one transaction; four readers count the values for 4 s. `NativeStore` 6.1.0, reads that saw two values:

| Reader isolation | Run 1 | Run 2 |
|---|---|---|
| no transaction | 107 of 75,381 | 112 of 85,114 |
| `READ_COMMITTED` | 115 of 44,677 | 193 of 59,833 |
| `SNAPSHOT_READ` | 148 of 45,958 | 211 of 60,541 |
| `SNAPSHOT` | 191 of 84,031 | 90 of 42,095 |
| `SERIALIZABLE` | 0 | 0 |

`MemoryStore` showed none. 6.2.0-M2 and later showed none on `NativeStore`.

### 5. 6.2.0 before release: lost updates

Counter after 400 commits that returned (three runs each, same `Serial.java`):

| Scenario | 6.1.0 | 6.2.0-M4 | snapshot 2026-12-04 |
|---|---|---|---|
| native, read with `getStatements` | 400, 400, 400 | **338, 366, 260** | **201, 181, 351** |
| native, read with `SELECT` | 400, 400, 400 | **362, 381, 391** | **391, 206, 390** |
| native, `DELETE/INSERT` update | 400, 400, 400 | 400, 400, 400 | 400, 400, 400 |
| LMDB, read with `getStatements` | 400 (patched) | **358, 354, 339** | **367, 372, 374** |
| LMDB, read with `SELECT` | 400 (patched) | **378, 383, 380** | **384, 388, 396** |
| LMDB, `DELETE/INSERT` update | 400 (patched) | **385, 387, 381** | **393, 394, 393** |
| LMDB, names with two owners via `hasStatement` | 0 (patched) | **24, 27, 30** | **11, 12, 10** |

The loss is on disk: the same value is read after reopening. One earlier snapshot run left the native counter with two values, 227 and 229. `MemoryStore` was correct from 6.2.0-M2 on. `NativeStore` was correct in 6.1.0 and 6.2.0-M1 and wrong from M2.

## Cause

**1, read at tag 6.1.0, not patched.** `ValueStore.initTermIndexes` stores the configured index strings, empty by default, over the loaded properties with `setTripleIndexes` and `setTripleTermIndexes`. A new store is saved without a usable triple-term key, and on reopen `getTripleTermIndexSpecs` throws. When the term key is present, the same method has just overwritten `triple-indexes` in memory, and `TripleStore.getIndexSpecs` throws instead. With `tripleIndexes` set, the last setter leaves `StoreProperties` marked clean and nothing is saved. The settings table matches this reading.

**2, confirmed by patch.** `PersistentSet.remove` begins a write transaction on the id-set environment and returns without committing it. `filterUsedIdsInTripleStore` can remove every id that way, leaving the transaction open and the set empty, so nothing later commits it on that thread. The next thread to grow the set commits a transaction it did not begin and then waits in `mdb_txn_begin` for a writer lock that, on Windows, only the beginning thread can release (the last step is inferred from the LMDB contract and the Linux result). [`set-transaction.py`](../probes/rdf4j/patch/set-transaction.py), applied after the other patch, commits the set at the end of `filterUsedIdsInTripleStore`; `Hang2` and the whole LMDB `Serial` workload then finish.

**3, confirmed by patch and by control.** `createTripleStoreExecutor` runs the ingest task on a virtual thread. The task begins the triple store's write transaction, yields while it waits for operations, and commits, possibly on another carrier. The writer lock then stays with the first carrier until that OS thread exits; 30 s is consistent with an idle carrier being retired (inferred). One carrier, or a platform ingest thread, removes the delay. 6.2.0-M2 uses a single platform thread.

**4 and 5: not established.** 6.2.0-M2 contains a large rework of `rdf4j-sail-base` publication (GH-6070). For 5, turning `supportsStreamingWritePreflight` off in `NativeSailStore` of M4 did not help.

## Upstream search

Searched eclipse-rdf4j/rdf4j on 2026-12-05. No issue found for the reopen failure (the message matches only the unrelated PR #6229), for the hang in `PersistentSetFactory`, or for lost updates in 6.2.0. Related: [#5978](https://github.com/eclipse-rdf4j/rdf4j/pull/5978) (open, opening 5.3.x LMDB stores), [#6124](https://github.com/eclipse-rdf4j/rdf4j/issues/6124) (open, `SERIALIZABLE` observation ownership) and its closed PR #6125, whose text reports a separate unresolved open-result scenario as `serializabilityContract=VIOLATED` on all three stores. Nothing was filed upstream at the time. Finding 5 was reported on 2026-12-06 as [eclipse-rdf4j/rdf4j#6568](https://github.com/eclipse-rdf4j/rdf4j/issues/6568), see [the upstream reports list](../upstream-reports.md).

## What held

- `NativeStore` 6.1.0 was correct in all eight `SERIALIZABLE` scenarios, three runs, and again through `@AsyncTest`.
- The deterministic two-connection claim is rejected by `MemoryStore` and `NativeStore` in 6.1.0.
- `MemoryStore` readers never saw zero or two values in the single-writer check.
- On Linux, findings 2 and 3 did not reproduce.

## async-test-lib

[`Rdf4jProbeTest.java`](../probes/rdf4j/src/test/java/com/example/Rdf4jProbeTest.java): 8 threads; 100 rounds of claims, 100 rounds of reads and writes on `NativeStore`, and an `LmdbStore` increment with a 60 s budget. The assertions after the bodies count the damage.

| | agent off (2 runs) | agent on, default (2 runs) | agent on, `detectAll` |
|---|---|---|---|
| `MemoryStore` claim: names of 100 without exactly one owner | 52, 57 | 0, 0 | 3 |
| `NativeStore` claim (control) | 0, 0 | 0, 0 | 0 |
| `MemoryStore` claim under `synchronized` (control) | 0, 0 | 0, 0 | 0 |
| `NativeStore` `SNAPSHOT` reads that saw two values | 20, 24 of 14,000 | 0 of 22,500, 0 of 14,000 | 0 of 14,000 |
| `LmdbStore` increment | timeout, 0 of 50 rounds | timeout, 0 of 50 rounds | timeout, 0 of 50 rounds |

`@AsyncTest` found both isolation failures with the agent off, and the hang in every run. Four defects or gaps of the library's own, filed:

- [#1840](https://github.com/PIsberg/async-test-lib/issues/1840) [P2]: on virtual workers, the default, the timeout report has no worker stack at all, so the `mdb_txn_begin` frame that explains the hang is missing. Checked with [`StuckDumpTest.java`](../probes/rdf4j/src/test/java/com/example/StuckDumpTest.java).
- [#1842](https://github.com/PIsberg/async-test-lib/issues/1842) [P3]: the agent hides both races (table above), and no detector reported them in those runs.
- [#1841](https://github.com/PIsberg/async-test-lib/issues/1841) [P3]: `SemaphoreMisuseDetector` grades permits still held at a timeout as a VERDICT leak, also on code that releases in `finally`.
- [#1843](https://github.com/PIsberg/async-test-lib/issues/1843) [P3]: `InterruptMonitor` and `InterruptSwallowingDetector` report `SailSourceBranch$1.removeThisFromPendingWithoutCausingDeadlock` and `AbstractSailConnection.rollback`, which restore the interrupt outside the reported handler. Checked with [`DeferredRestoreTest.java`](../probes/rdf4j/src/test/java/com/example/DeferredRestoreTest.java).

The other reports in the hung run (`LockLeakDetector`, `LivelockDetector`) describe the threads stuck behind the hang.

## Running it

```bash
cd async-findings/probes/rdf4j            # JAVA_HOME must be a JDK 25
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp-6.1.0.txt
J="$JAVA_HOME/bin/java --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED"
CP="target/classes;$(cat target/cp-6.1.0.txt)"     # ':' instead of ';' on Linux
$J -cp "$CP" com.example.Reopen           # finding 1; ./reopen.sh 6.1.0 for the settings table
$J -cp "$CP" com.example.Hang2            # finding 2
$J -cp "$CP" com.example.Hang             # finding 3; add the argument: busy
$J -cp "$CP" com.example.Serial memory native      # findings 4 and 5
$J -cp "$CP" com.example.Visible native            # finding 4
mvn test -Dprobe.agent=                   # @AsyncTest, agent off; plain mvn test for agent on
# other versions: add -Drdf4j.version=6.2.0-M4 to the mvn command and use that cp file
# patches: python -I patch/platform-ingest-thread.py <6.1.0 checkout> <dir>; python -I patch/set-transaction.py <dir>
#          then javac LmdbSailStore.java into a directory placed first on the class path
```

## Not verified

- macOS, and findings 4 and 5 on Linux.
- The cause of findings 4 and 5. Whether 4 and 5 share one.
- Whether a store that skipped writing `store.properties` (the working rows of finding 1) survives a later upgrade; only a one-statement reopen was checked.
- The RDF4J server and workbench, SHACL validation under concurrency (the jar is on the probe's class path, no scenario was written), and the HTTP repository.
- async-test-lib `main`: the four issues were reproduced on 1.15.0; #1840 and #1841 were also read against `main` at d49a27768.
