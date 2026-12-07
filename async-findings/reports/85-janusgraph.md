# 85. JanusGraph 1.2.0: one interrupted thread disables an embedded BerkeleyJE graph until the JVM restarts, and multi-threaded transactions fail on first use of a schema name (high)

Build: `org.janusgraph` `janusgraph-core`, `janusgraph-berkeleyje` and `janusgraph-inmemory` **1.2.0** (latest stable: the newest non-snapshot version in `maven-metadata.xml` on Maven Central, and the latest GitHub release, 2026-10-25; BerkeleyJE `com.sleepycat:je` 18.3.12). async-test-lib and async-test-agent 1.15.0 from Maven Central. JDK 21.0.13.1, Windows 11. Probe: [`probes/janusgraph/`](../probes/janusgraph/). Agent: `fields=true;collections=true;includes=com.example;org.janusgraph`.

Picked for severity: JanusGraph is a graph database, and its uniqueness constraints and embedded stores are what an application trusts with its only copy of the data.

## Result

| # | Finding | Backends | Known upstream |
|---|---|---|---|
| 1 | After one thread is interrupted during a graph operation, every later transaction fails, also on other threads, until the JVM is restarted | BerkeleyJE | yes, [#2120](https://github.com/JanusGraph/janusgraph/issues/2120), open |
| 2 | In a multi-threaded transaction with automatic schema creation, concurrent first use of a name throws `SchemaViolationException` in most threads | BerkeleyJE, in-memory | in part, discussion [#3470](https://github.com/JanusGraph/janusgraph/discussions/3470) (0.6.1), unanswered |

No run showed a returned commit being lost, and the uniqueness constraints held in every run.

### 1. One interrupt ([`Interrupt.java`](../probes/janusgraph/src/main/java/com/example/Interrupt.java), [`Timeout.java`](../probes/janusgraph/src/main/java/com/example/Timeout.java))

`Interrupt.java`: one thread reads (or writes) in a loop and is interrupted after 20 to 26 ms; then another thread opens a transaction. This is repeated until a transaction fails.

| | BerkeleyJE | in-memory |
|---|---|---|
| interrupts until the graph stopped working | 1 to 5, in every run | none in 50 |
| 20 more transactions 5 s later | 20 of 20 fail | |
| `graph.close()`, then open the same directory in the same JVM | close returns, the open fails with `InterruptedException` | |
| open the directory in a new JVM | works, a new commit returns (checked after one run) | |

`Timeout.java` runs the path Gremlin Server uses when a request exceeds `evaluationTimeout` (500 ms here): a `GremlinExecutor` evaluates a read loop. On BerkeleyJE an unrelated commit failed with `InterruptedException` after 15, 3 and 5 timed out requests in three runs. On the in-memory backend it still worked after 20.

```
com.sleepycat.je.ThreadInterruptedException: (JE 18.3.12) Environment must be closed, caused by:
  com.sleepycat.je.ThreadInterruptedException: Environment invalid because of previous exception: ... THREAD_INTERRUPTED
```

### 2. Multi-threaded transactions and automatic schema ([`SharedSchema.java`](../probes/janusgraph/src/main/java/com/example/SharedSchema.java))

Eight threads use one transaction from `graph.newTransaction()`, as the "Multi-Threaded Transactions" section of the documentation allows, and each adds a vertex with the same new vertex label and property key and a self-edge with a new edge label. Automatic schema creation is the default. 100 rounds, so 800 attempts:

| Run | `SchemaViolationException` thrown | Rounds whose committed graph holds more vertices than the successful calls |
|---|---|---|
| BerkeleyJE, 3 runs | 700, 700, 700 | 0, 0, 0 (1 in an earlier run) |
| in-memory, 3 runs | 696, 650, 685 | 42, 65, 50 |
| both, one thread | 0 | 0 |
| both, patched, 3 runs | 0, 0, 0 | 0, 0, 0 |

```
SchemaViolationException: Adding this property for key [~T$SchemaName] and value [vl label0]
  violates a uniqueness constraint [SystemIndex#~T$SchemaName]
```

The error names an internal key, so nothing tells the caller that a retry would succeed. If the transaction is then committed, vertices from calls that threw can be in it, for example three vertices with the label for one successful call. No duplicate schema type appeared.

## Cause

**1, read from the exception and upstream, not patched.** BerkeleyJE invalidates its whole environment when a thread is interrupted inside it. JanusGraph 1.2.0 keeps using that environment. [#4425](https://github.com/JanusGraph/janusgraph/pull/4425) reopened the environment after an interrupt and was reverted by [#4702](https://github.com/JanusGraph/janusgraph/pull/4702) because the TinkerPop tests failed. Why a reopen within the same JVM also fails was not traced.

**2, confirmed by patch.** `StandardJanusGraphTx.getOrCreateVertexLabel`, `getOrCreatePropertyKey` and `getOrCreateEdgeLabel` look the name up and create it when absent, with nothing held between the two. [`sync-get-or-create.py`](../probes/janusgraph/patch/sync-get-or-create.py) makes the four methods (one has two overloads) `synchronized`; the failures go away. `getOrCreateVertexLabel` reads the same on `master` today. The patch is a diagnosis, not a proposed fix: it was not run against the JanusGraph tests.

## Upstream search

Searched JanusGraph/janusgraph issues, pull requests and discussions on 2026-12-05. Finding 1 is #2120, open since 2020 and reopened by the revert; the BerkeleyJE documentation page of 1.2.0 does not mention interrupts. For finding 2, discussion #3470 shows the same exception from a threaded transaction on 0.6.1, with no answer; no issue was found. Nothing was filed upstream; that is the owner decision.

Reported upstream on 2026-12-07 as [JanusGraph/janusgraph#5151](https://github.com/JanusGraph/janusgraph/issues/5151) (finding 2), see [the upstream reports list](../upstream-reports.md).

## What held

With the documented `ConsistencyModifier.LOCK` on the constraints, 8 threads:

| Check | Result |
|---|---|
| unique index, counter, `ONE2ONE` edge: separate transactions, 50 rounds, both backends ([`Race.java`](../probes/janusgraph/src/main/java/com/example/Race.java)) | 0 wrong rounds |
| `SINGLE` property, unique index, `ONE2ONE`, independent writes: one shared transaction, 200 rounds, both ([`Shared.java`](../probes/janusgraph/src/main/java/com/example/Shared.java)) | 0 wrong rounds |
| unique index across two graph instances on one BerkeleyJE directory, 200 rounds | 0 wrong rounds |
| automatic schema, separate transactions, 100 rounds, both | 0 wrong rounds, 0 duplicate types (losers get `PermanentLockingException` or `SchemaViolationException`) |
| database cache on: a new transaction 300 ms after each of 200 commits, with 8 readers, both | 0 stale reads |
| adding a composite index to existing data while 4 threads write (build, `REINDEX`, enable), both | 0 vertices missing from the index |

`Race.java` also has a case without `LOCK` on a key or its index: concurrent updates of an indexed property on the in-memory backend left stale index entries in 50 of 50 rounds, so `has("tag", x)` returned a vertex whose tag was not `x`. The consistency and in-memory backend documentation pages say to expect conflicts like this, so it is not counted as a finding.

## async-test-lib

[`JanusProbeTest.java`](../probes/janusgraph/src/test/java/com/example/JanusProbeTest.java): a unique-index control, one threaded transaction per round, and a read loop on BerkeleyJE that runs into `timeoutMs = 3000`, followed by an ordinary test that commits.

| | agent off (1 run) | agent on, default (2 runs) | agent on, `detectAll` (1 run) |
|---|---|---|---|
| unique index control: wrong rounds | 0 | 0, 0 | 0 |
| threaded transaction: calls of 400 that threw | 331 | 350, 350 | 350 |
| commit after the timed out test | fails | fails, fails | works |
| detectors that reported | `LivelockDetector` | `InterruptMonitor`, `AtomicityValidator`, `LivelockDetector` | those, plus `InterruptSwallowingDetector`, `NonAtomicConcurrentMapUpdateDetector`, `SharedCollectionDetector`, `VirtualThreadPinningDetector` |

`@AsyncTest` reproduces both findings; finding 1 in 3 of 4 runs, since the interrupt has to land inside BerkeleyJE. No detector names the `getOrCreate*` race; the exceptions do. The `InterruptMonitor` and `InterruptSwallowingDetector` finding is correct: `ReentrantTransactionLock.lock` (line 41 at 1.2.0) catches `InterruptedException`, logs it, throws "Possible dead lock detected" and does not restore the flag. The other detector reports were not checked against the source and are not counted either way.

One practical note for anyone testing an embedded BerkeleyJE graph: a timed out `@AsyncTest` interrupts its workers, which triggers finding 1, so later tests sharing the graph can fail for that reason. This follows from how timeouts work, and no library issue was filed. No new async-test-lib defect this iteration.

## Running it

```bash
cd async-findings/probes/janusgraph          # JAVA_HOME must be a JDK 21
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java -Dorg.slf4j.simpleLogger.defaultLogLevel=error"
CP="target/classes;$(cat target/cp.txt)"     # ':' instead of ';' on Linux
$J -cp "$CP" com.example.Interrupt           # finding 1; then com.example.Reopen <directory it prints>
$J -cp "$CP" com.example.Timeout             # finding 1 through GremlinExecutor
$J -cp "$CP" com.example.SharedSchema        # finding 2; -Dthreads=1 for the control
$J -cp "$CP" com.example.Race                # also Shared, Schema, TwoGraphs, Reindex
$J -Djanus=cache.db-cache=true,cache.db-cache-time=0 -cp "$CP" com.example.Stale
mvn test -Dprobe.agent=                      # @AsyncTest, agent off; plain mvn test for agent on
# patch: python -I patch/sync-get-or-create.py <StandardJanusGraphTx.java at v1.2.0> target/patch-src
#        javac -proc:none -cp "$CP" -d target/patch-classes target/patch-src/StandardJanusGraphTx.java
#        and put target/patch-classes first on the class path
```

## Not verified

- Linux and macOS.
- A running Gremlin Server: `Timeout.java` uses its `GremlinExecutor` in process.
- Distributed backends (Cassandra, HBase), mixed indexes, TTL and transaction recovery.
- Whether data committed just before the interrupt can be lost; the reopen check did not account for each commit.
- JanusGraph `master`: only the source of `getOrCreateVertexLabel` was compared.

## Also this iteration

Apache Jackrabbit Oak 2.8.0 (`oak-jcr` on the in-memory and segment tar node stores, [`probes/oak/`](../probes/oak/)) was tried first. Four sessions, 200 rounds: `LockManager.lock` on an unlocked node told more than one session it had the lock in 158 to 200 rounds, and two or more sessions saving identical content all succeeded in 200 of 200, while saves with differing content were refused correctly. Oak documents both: its "Differences to Jackrabbit 2" page calls locking "fuzzy" and not a synchronization tool, and its transactional model page says a later save fails only on incompatible changes. Not counted as a finding, and no `@AsyncTest` probe was written.
