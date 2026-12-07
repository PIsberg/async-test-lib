# SOFAJRaft RheaKV 1.4.1: on RocksDB, conditional writes applied in one batch all see the old value, and replicas diverge (critical)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. com.alipay.sofa:jraft-rheakv-core **1.4.1** (latest in Maven Central metadata and the latest GitHub release, read 2026-12-04). Probe dependencies pinned to the latest releases in Maven Central metadata: netty 4.2.21.Final, rocksdbjni 11.14.0, hessian 4.0.4, sofa-common-tools 2.1.1, guava 33.8.0-jre, commons-compress 1.28.0, commons-io 2.22.0, commons-lang3 3.22.0, jna 5.19.1, asm 9.11.1, slf4j-simple 2.0.20 (an earlier run on the versions the library ships, rocksdbjni 8.8.1 among them, gave the same kind of results). JDK 27.0.1.1 with `--add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED`, Windows 11. Probe `rheakv/`: three store nodes and one client in one JVM on loopback, one region, no placement driver. Agent `fields=true;collections=true`, `includes=com.example;com.alipay.sofa.jraft`, license mock mode.

Picked for severity: a replicated key-value store with compare-and-put. If a conditional write is not atomic, or replicas disagree, callers lose data and a failover changes what they read.

## Conditional writes in one batch are all judged against the value before the batch [critical]

The raft state machine hands consecutive operations of one kind to the store as one batch. RocksDB is the default storage. `RocksRawKVStore` answers every `compareAndPut`, `putIfAbsent` and `getAndPut` of a batch from one `multiGet` taken before any of them is applied.

`Direct.java` (no cluster, no threads) hands the store two operations on one key, as the state machine does:

| Two operations in one batch | RocksDB 1.4.1 | RocksDB patched | Memory storage 1.4.1 |
|---|---|---|---|
| `compareAndPut(start→A)`, `compareAndPut(start→B)` | **true, true**; value B | true, false; value A | true, false; value A |
| `putIfAbsent(A)`, `putIfAbsent(B)` | **previous null, null**; value B | previous null, A; value A | previous null, A; value A |
| `getAndPut(A)`, `getAndPut(B)` on "start" | **previous start, start**; value B | previous start, A; value B | previous start, A; value B |

### Through the cluster: several winners

`Plain.java`, 8 threads sharing one client, three runs per configuration:

| Check | RocksDB 1.4.1 | RocksDB patched | Memory 1.4.1 |
|---|---|---|---|
| counter incremented by read + `compareAndPut`, 400 acknowledged | **final value 178, 195, 223** | 400, 400, 400 | 400, 400, 400 |
| `putIfAbsent`, 100 keys: keys with more than one "I created it" | **99, 97, 91** | 0 | 0 |
| `getAndPut`, 401 previous values: distinct | **105, 125, 106** | 401 | 401 |

`Replicas.java` lets 8 threads try to move each of 100 keys from `"start"` to their own name, so 100 successes are correct. RocksDB accepted **547, 580 and 629**; patched and Memory accepted 100.

### The three nodes end up with different data

The leader and the followers do not cut the log into the same batches, so they do not reach the same result. `Replicas.java` reads each node's own storage afterwards, then stops the leader:

| | RocksDB 1.4.1, 3 runs | RocksDB patched | Memory 1.4.1 |
|---|---|---|---|
| `compareAndPut` keys whose three copies differ | **72, 59, 47** of 100 | 0 | 0 |
| `putIfAbsent` keys whose three copies differ | **19, 24, 21** of 100 | 0 | 0 |
| linearizable reads that change when the leader stops, with no write in between | **72, 59, 47** of 100 | 0 | 0 |

Earlier runs on the shipped dependency versions: 70, 71, 75 and 75 differing keys.

### No concurrency needed: a node that catches up applies a different history

`Replay.java` uses one thread and one call at a time. One follower is down while it writes. Each key gets `compareAndPut(start→first)`, which succeeds, and `compareAndPut(start→second)`, which the leader refuses (100 of 100). The follower is then restarted and replays the log:

| Keys on which the restarted node differs from the leader | RocksDB 1.4.1, 3 runs | RocksDB patched | Memory 1.4.1 |
|---|---|---|---|
| put, compareAndPut, compareAndPut per key | **100/100** each run | 0/100 | 0/100 |
| 100 successful then 100 refused `compareAndPut` | **28/100** each run | 0/100 | 0/100 |
| 100 successful then 100 refused `putIfAbsent` | **28/100** each run | 0/100 | 0/100 |

The restarted node holds `second`, a value the cluster told the only client it had refused. 28 matches the default batch size of 128 (`rhea.rocksdb.user.max_batch_write_size`): 100 first writes plus 28 refused ones fall into the first batch (inferred from the numbers, not traced).

## Cause (read, then confirmed by a patch)

`RocksRawKVStore.batchCompareAndPut` (line 631 at tag v1.4.1), `batchPutIfAbsent` (811) and `batchGetAndPut` (564) override the defaults in `BatchRawKVStore`. Each reads all keys once, decides every operation from that snapshot, then writes one `WriteBatch`. A batch of one operation takes a separate, correct path, which is why sequential calls behave. `BatchRawKVStore`'s defaults, and `MemoryRawKVStore`, apply operations one after another.

`patch/apply-batches-one-at-a-time.py` replaces the three overrides with that loop. Compiled in front of the released jar, every failing row above becomes correct. A fix that keeps one write per batch would have to read through the pending writes of that batch.

Age: the `multiGet` form is in the source at tags 1.2.6 and 1.3.0 (read, not run). `compareAndPut` batching came with commit fcd642b (2019-07-05), `putIfAbsent` batching with 991b943 (2019-07-07). The storage package on `master` (30fc568, 2026-11-20) does not differ from v1.4.1.

Upstream search: no open or closed issue or pull request found for `batchCompareAndPut`, concurrent `compareAndPut` or `putIfAbsent` results, or diverging RheaKV replicas (GitHub issue search, 2026-12-04). Nothing was filed upstream from this iteration. Reported upstream on 2026-12-06 as [sofastack/sofa-jraft#1284](https://github.com/sofastack/sofa-jraft/issues/1284), see [the upstream reports list](../upstream-reports.md).

## What held

On RocksDB 1.4.1, 8 threads, three runs: `getSequence` (800 ranges, 0 overlaps, 0 gaps), `merge` (400 acknowledged, 400 stored), asynchronous put then get (800 reads, 0 stale), and the distributed lock (240 acquisitions, 0 overlapping holders, fencing tokens always increasing).

## async-test-lib

`RheaKvProbeTest` (`@AsyncTest`, 8 threads, 50 invocations):

| Run | Control: every `merge` is there | Keys with several `compareAndPut` winners / with differing replicas, of 50 |
|---|---|---|
| RocksDB, default selection | passed | **41 / 45** |
| RocksDB, `detectAll` | passed | **47 / 36** |
| Memory, default selection | passed | 0 / 0 |

The test's own assertions find the defect. No detector names it, and none was expected to: the faulty code runs on one state machine thread, with no shared-memory race.

### New defect: InterruptMonitor reports a rethrown interrupt as swallowed (#1821)

The only findings in these runs are FACT/HIGH "InterruptedException ... is neither rethrown nor restored" at `AbstractPlacementDriverClient.getLeader` (lines 265, 276 and 290; under `detectAll`, InterruptSwallowingDetector says the same). All three handlers call `ThrowUtil.throwException(e)`, a generic sneaky throw that never returns. The findings are false. `SneakyRethrowTest` reproduces it in 10 lines against 1.15.0; the twin whose handler is `throw e` stays silent. The agent's `InterruptHandlerWeaver` follows only the handler's own method. Filed as [#1821](https://github.com/PIsberg/async-test-lib/issues/1821) [P2].

## Not verified

- Multi-region clusters, the placement driver, region splits.
- A restart of all nodes, and snapshot install. Both change how the log is cut into batches.
- Releases before 1.4.1 were read, not run.
- Linux. Real network partitions.
- The patch was checked with these probes only, not with the project's test suite, and its cost in throughput was not measured.

## Also this iteration

- RheaKV does not start on JDK 27 without `--add-opens java.base/java.lang=ALL-UNNAMED`: `StringBuilderHelper` reflects into `AbstractStringBuilder`.
- Run the plain probes: `mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt`, then `java <add-opens> [-Dstorage=Memory] -cp "target/classes;<cp>" com.example.Replay` (`Direct`, `Replicas`, `Plain`). For the patched runs, clone sofa-jraft at v1.4.1, run the patch script on `RocksRawKVStore.java`, compile the result with `javac -proc:none` and put its output first on the class path.

## Upstream

On 2026-12-07 the maintainer opened [sofa-jraft#1285](https://github.com/sofastack/sofa-jraft/pull/1285); `RheaKvProbeTest` fails on 1.4.1 and passes with it (comment posted); see [the upstream reports list](../upstream-reports.md).
