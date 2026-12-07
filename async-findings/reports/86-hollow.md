# 86. Netflix Hollow 7.17.0: `HollowSparseIntegerSet` loses a value on every delta that modifies its record, until the set is empty (high)

Build: `com.netflix.hollow:hollow` **7.17.0** (latest release on Maven Central, read from `maven-metadata.xml`; GitHub release of 2026-12-03). async-test-lib and async-test-agent 1.15.0 from Maven Central. JDK 21.0.13.1, Windows 11. Probe: [`probes/hollow/`](../probes/hollow/). Agent: default options with `includes=com.example;com.netflix.hollow`; `fields=true;collections=true` where stated.

Picked for severity: Hollow publishes an application data set to every instance that consumes it, and its indexes are how those instances decide whether a record exists.

## Result

`HollowSparseIntegerSet` with `listenForDeltaUpdates()`, over the unique key `id` of 1,000 records that are never removed, a tenth of them modified per delta ([`SparseSet.java`](../probes/hollow/src/main/java/com/example/SparseSet.java)):

| After delta | 0 | 1 | 5 | 10 | 20 | 60 |
|---|---|---|---|---|---|---|
| ids in the data | 1000 | 1000 | 1000 | 1000 | 1000 | 1000 |
| ids the set holds | 1000 | 901 | 589 | 346 | 123 | **0** |

Nothing throws and nothing is logged by the probe: `get` answers `false`. With four threads asking while 200 deltas were applied, 1,156,922,545 of 1,234,282,623 calls answered `false`. With the upstream change applied ([`pr873.py`](../probes/hollow/patch/pr873.py)) the set held 1000 after every delta and 0 of 1,952,239,619 calls answered `false`.

**Known upstream:** [Netflix/hollow#873](https://github.com/Netflix/hollow/pull/873) describes this and is open, unmerged, since 2026-10-14. It states that every release since 2.7.0 is affected (read, not tested). 7.17.0 was released after it was opened and still has the defect.

## Cause

Confirmed by patch. A modified record reaches a type listener as a removed ordinal and an added ordinal with the same value. `HollowSparseIntegerSet.endUpdate` sets the added values first and clears the removed ones after.

## Upstream search

Searched Netflix/hollow issues and pull requests for the class name on 2026-12-05: #873 above, plus unrelated performance changes. Nothing was filed or commented upstream.

## What held

| Check | Runs | Result |
|---|---|---|
| 8 threads populating full and incremental cycles, followed by deltas, every record compared ([`Produce.java`](../probes/hollow/src/main/java/com/example/Produce.java)) | 40 cycles, 4,000 ids, with and without type resharding | 0 wrong cycles |
| 6 readers on a primary key index and a hash index while deltas are applied ([`Reads.java`](../probes/hollow/src/main/java/com/example/Reads.java)) | 150 deltas, 13 and 22 million reads; with resharding between 8 and 256 shards, 79 and 82 million | 0 missing, 0 wrong |
| cycles that fail in publish, validation or population, a follower and fresh consumers compared ([`Fail.java`](../probes/hollow/src/main/java/com/example/Fail.java)) | 45 runs of 120 cycles: full and incremental, resharding, partitioned ordinal map with hole filling | 0 wrong, 0 failed refreshes |
| version holds, new in 7.17.0, read while the consumer moves forwards and backwards ([`Holds.java`](../probes/hollow/src/main/java/com/example/Holds.java)) | about 70 million records, direct lookup on and off, with resharding | 0 wrong |
| indexes created on a second thread during a refresh ([`LateIndex.java`](../probes/hollow/src/main/java/com/example/LateIndex.java)) | 150 rounds per index, with and without the refresh lock | 0 stale |
| first records given to a new `HollowObjectMapper` by 8 threads ([`FirstUse.java`](../probes/hollow/src/main/java/com/example/FirstUse.java)) | 2,000 rounds | 0 wrong |

## async-test-lib

[`HollowProbeTest.java`](../probes/hollow/src/test/java/com/example/HollowProbeTest.java): 8 threads, 100 rounds; in each, one publishes and applies a delta while seven read through a primary key index, the sparse set, or version holds.

| | agent off (2 runs) | agent, default options (2 runs) | agent, default options, `detectAll` (1 run) |
|---|---|---|---|
| sparse set: `false` of 70,000 calls | 62,926 and 62,685 | 62,731 and 62,747 | 62,728 |
| sparse set: ids held after the run, of 500 | 0, 0 | 0, 0 | 0 |
| primary key index: bad answers | 0, 0 | 0, 0 | 0 |
| version holds: wrong of 350,000 records | 0, 0 | 0, 0 | 0 |
| detectors that reported | none | `AtomicityValidator` | that and `VirtualThreadPinningDetector` |

The assertions after each `@AsyncTest` catch the defect. No detector report concerns the sparse set; the others were not checked against the source and are not counted.

**With `fields=true;collections=true` the probe does not finish.**

- With the sparse set built in `@BeforeAll`, 3 of 3 runs were stopped after 560 s. The thread dump is in `HappensBefore.SyncClock.find`, under the constructor of `HollowSparseIntegerSet`, which reads all 524,288 elements of an `AtomicReferenceArray` once. A minimal test without Hollow ([`ArrayScanTest.java`](../probes/hollow/src/test/java/com/example/ArrayScanTest.java)) shows the cost is quadratic: 5,000 elements 131 ms, 20,000 2.4 s, 80,000 77 s, against 1 ms with the agent off. Filed as [#1848](https://github.com/PIsberg/async-test-lib/issues/1848) (P2).
- Without the sparse set, the primary key test passed and the version hold test did not finish (stopped at 560 s and at 130 s). A thread dump showed workers publishing field events and the drain thread in `AtomicityValidator.releaseConfinedOwnersLocked`. This resembles the record retention described in [#1637](https://github.com/PIsberg/async-test-lib/issues/1637); it was not isolated and nothing new was filed for it.
- In that run `InterruptMonitor` reported `SimultaneousExecutor.awaitUninterruptibly` (line 217 at 7.17.0). The report is accurate: the catch block is empty and the interrupt flag is not restored.

## Running it

```bash
cd async-findings/probes/hollow          # JAVA_HOME must be a JDK 21
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java"
CP="target/classes;$(cat target/cp.txt)"     # ':' instead of ';' on Linux
$J -cp "$CP" com.example.SparseSet           # the finding; -Dreaders=4 -Dcycles=200 for the concurrent count
$J -cp "$CP" com.example.Produce             # also Reads, Fail, Holds, LateIndex, FirstUse
$J -Dreshard=true -Dswing=true -cp "$CP" com.example.Reads    # resharding; Fail also takes -Dincremental=true
# patch: python -I patch/pr873.py <HollowSparseIntegerSet.java at v7.17.0> target/patch-src
#        javac -proc:none -cp "$CP" -d target/patch-classes target/patch-src/HollowSparseIntegerSet.java
#        and put target/patch-classes first on the class path
mvn test -Dprobe.agent=                      # @AsyncTest, agent off; plain mvn test for default agent options
mvn test -Dtest=ArrayScanTest -Dprobe.stuck=true '-Dprobe.agent=-javaagent:${se.deversity.async-test-lib:async-test-agent:jar}=fields=true;includes=com.example'
```

## Not verified

- Linux and macOS.
- Releases other than 7.17.0.
- Generated client APIs, object caches, expiring object longevity, shared memory mode, filtered consumers and the Hollow history tools.
- Sets built with a predicate, or over a field that is not unique.
- async-test-lib `main`: `SyncClock.find` was read there (d49a27768), not run.

## Upstream

On 2026-12-07 `HollowProbeTest` was run against the draft upstream fix [Netflix/hollow#873](https://github.com/Netflix/hollow/pull/873#issuecomment-7487574999) and the result posted there: 0 of 500 ids held on 7.17.0, 500 of 500 with the PR; see [the upstream reports list](../upstream-reports.md).
