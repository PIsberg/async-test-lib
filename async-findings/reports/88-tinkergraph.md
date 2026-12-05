# 88: Apache TinkerPop 3.8.3 `TinkerTransactionGraph`: a committed edge can have no vertex, closing such a graph empties its saved file, and concurrent commits break the index (high)

Build: `org.apache.tinkerpop:tinkergraph-gremlin` 3.8.3 (the latest release on Maven Central; the metadata's `release` entry is 4.0.0-beta.4, a beta), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13.1, Windows 11. Probe: [`probes/tinkergraph/`](../probes/tinkergraph/). Agent arguments: `includes=com.example;org.apache.tinkerpop.gremlin.tinkergraph`, plus `fields=true;collections=true` where the table says so.

Picked for severity: `TinkerTransactionGraph` is the transactional TinkerGraph, with commit and rollback, and can save itself to a file. Silent damage to a committed graph or to that file would be high. The reference documentation recommends it for test environments, which limits who is exposed.

The documentation says it "provides the `read committed` transaction isolation level" with optimistic locking, so that "a transaction will throw a `TransactionException` if two different transactions attempt to lock the same element".

## Result

| # | what happens | needs concurrency | 3.7.8 | 3.8.3 | 4.0.0-beta.4 |
|---|---|---|---|---|---|
| 1 | `addEdge` to a vertex that another transaction has removed and committed returns, and so does `commit()`: the edge exists without that vertex | no | yes | yes | yes |
| 2 | `close()` on such a graph with a `graphLocation` throws, and the file saved earlier is left empty or cut off: 100 saved vertices are gone | no | yes | yes | not run |
| 3 | commits of **different** vertices that share an indexed value leave a committed vertex out of the index, or throw `NullPointerException` | yes | yes | yes | yes |
| 4 | when a commit throws that `NullPointerException`, half of the transaction is committed | follows 3 | yes | yes | no, rolled back |

### 1. An edge without a vertex

[`Dangling.java`](../probes/tinkergraph/src/main/java/com/example/Dangling.java) runs the steps one after the other: thread 1 reads vertices `a` and `b`, thread 2 removes one of them and commits, thread 1 calls `a.addEdge("knows", b)` and `commit()`. Both return. Afterwards the graph has 1 vertex and 1 edge; `g.E().outV().toList()` is `[null]` when `a` was removed, and a traversal that reads a property of the missing end throws `NullPointerException`. Removing the edge works.

[`Pairs.java`](../probes/tinkergraph/src/main/java/com/example/Pairs.java) starts two transactions together, each reading the vertices itself, on 3.8.3 for 20 s per pair:

| pair | rounds | graphs left with an edge missing a vertex |
|---|---|---|
| add edge a->b, remove vertex a | 593,486 | 6,316 |
| add edge a->b, remove vertex b | 588,132 | 27 |
| add edge with add edge, add with remove edge, remove edge with remove vertex, remove a with remove b | 518,183 to 718,864 each | 0 |

In 8 s per pair the first two gave 118 and 23 on 3.7.8, and 234 and 14 on 4.0.0-beta.4.

### 2. The saved graph is lost

[`Saved.java`](../probes/tinkergraph/src/main/java/com/example/Saved.java): a first session adds 100 vertices and closes; a second session opens the file, does the steps of 1, and closes.

| format | control (nothing removed): file after second close, reopen | with the dangling edge: file after second close, reopen |
|---|---|---|
| gryo | 5,893 bytes, 100 of 100 vertices | `close()` throws; **0 bytes**; 0 vertices |
| graphson | 13,572 bytes, 100 of 100 | `close()` throws; **0 bytes**; 0 vertices |
| graphml | 8,571 bytes, 100 of 100 | `close()` throws; 8,192 bytes; does not parse (`XMLStreamException`) |

Sizes before the second session were 5,867, 13,378 and 8,495 bytes. The gryo rows need `--add-opens java.base/java.util.concurrent.atomic=ALL-UNNAMED` on JDK 21; without it neither `TinkerGraph` nor `TinkerTransactionGraph` can save gryo at all, and the attempt leaves a 0 byte file ([`Gryo.java`](../probes/tinkergraph/src/main/java/com/example/Gryo.java)).

### 3. The index

[`Index.java`](../probes/tinkergraph/src/main/java/com/example/Index.java): every thread changes the indexed `colour` of vertices only it writes, so no two transactions touch the same element and none conflicts. After each round the lookup `g.V().has("colour", c)` is compared with a scan.

| 3.8.3 run | commits | wrong lookups | commits that threw `NullPointerException` |
|---|---|---|---|
| 8 threads, 1 vertex each, 2 colours, 300 rounds | 480,000 | 3 rounds, 1 vertex each | 0 |
| 4 threads, 1 vertex each, 4 colours, 20 rounds | 159,996 | 0 | 4 |
| 8 threads, 5 vertices each, 200 colours, 20 rounds | 319,997 | 0 | 3 |
| 8 threads, 5 vertices each, 4 colours, 20 rounds | 80,000 | 0 | 0 |
| 8 threads, 1 vertex each, 2 colours, no index, 20 rounds | 80,000 | not applicable | 0 |

The vertex missing from the lookup stays missing until its indexed property is written again.

### 4. Half a transaction

[`FailedCommit.java`](../probes/tinkergraph/src/main/java/com/example/FailedCommit.java): each of two threads, in one transaction, changes the colour of its own vertex and adds a new vertex. 5 of 5 attempts on 3.8.3 reached the `NullPointerException`. In each:

- another thread reads the **new colour**, and **not** the new vertex;
- the index lookup for that colour does not find the changed vertex;
- the thread whose commit failed, **after `rollback()`**, still reads the new vertex, which no other thread sees.

3.7.8 did the same in 2 of 2. On 4.0.0-beta.4 both halves were rolled back in 2 of 2.

## Cause (read in the 3.8.3 sources, each part confirmed by [`patch/fix.py`](../probes/tinkergraph/patch/fix.py))

1. `TinkerVertex.addEdge` checks `removed` first; `TinkerTransactionGraph.addEdge` then calls `addOutEdge` and `addInEdge`, whose `touch(vertex)` finds the vertex gone and sets `vertex.removed = true` "for the caller's own removed check to reject the write". `addEdge` has no check after that point.
2. `AbstractTinkerGraph.saveGraph` deletes the existing file and then writes the new one. Any failure in between loses the old one; the dangling edge is one such failure.
3. `TinkerTransactionalIndex.put` does `get`, `putIfAbsent`, `get`, `add` on the set of one indexed value, and `removeContainer` does `remove`, `isEmpty`, `keyMap.remove`. A remover can drop the set between the other thread's steps: the second `get` returns `null` (the `NullPointerException`), or the added vertex goes into a set that is no longer in the map.
4. `TinkerTransaction.doCommit` rolls back only on `TransactionException`. For any other exception the `finally` block still calls `commit` on every element the transaction **read**, which publishes the changed vertex, while the added one, never read, is not published and its thread-local draft is not cleared.

A second part of the concurrent form of 1: `doCommit` publishes vertices before edges, so a remover can read a vertex that lists an edge that is not there yet; `getEdgesTx` drops the missing one, and the remover removes the vertex without it.

| candidate fix | unpatched 3.8.3 | patched |
|---|---|---|
| refuse in `addEdge` when `touch` found a vertex removed: `Dangling` | both commits return | both refused with `TransactionException` |
| that alone: `Pairs`, the two bad pairs, 20 s each | 6,316 and 27 | 16 and 31 |
| plus publishing edges before vertices: `Pairs` | 6,316 and 27 | 0 and 0 |
| both: `Conflicts edges`, 2 threads, edges missing an end | 44 of 133; 54 of 94 in a second run | 0 of 9 |
| index add and remove as atomic `compute` calls: `Index`, 8 threads, 2 colours, 300 rounds | 3 wrong rounds | 0 of 300 |
| the same: `FailedCommit`, 5 attempts | `NullPointerException` in 5 of 5 | none in 5 attempts of 8 s |

The patch removes the cause of the `NullPointerException`; it does not change the `catch` of 4, and `saveGraph` is untouched. The patched classes were not run against TinkerPop's own tests.

## Upstream search

Apache JIRA, project TINKERPOP, text searches for `TinkerTransactionGraph` with `concurrent`, `TinkerTransactionalIndex`, `NullPointerException`, `dangling edge`, `orphan edge`, `removed vertex`, `atomic commit`, and for `saveGraph` / `graphLocation`; GitHub pull requests of `apache/tinkerpop` for `TinkerTransactionGraph`. None of 1 to 4 found. TINKERPOP-3292, 3293 and 3298, fixed in 3.8.3, are other index and isolation defects.

Read on `master` (not built): `put` and `removeContainer` of the index are unchanged; `doCommit` still publishes vertices before edges; `addEdge`, now in `TinkerStorageGraph`, has no check after `addOutEdge` and `addInEdge`; the `catch` now covers `RuntimeException` and `Error`; no `saveGraph` was found, persistence there is the storage engines of TINKERPOP-3282. 3.8-dev and 3.7-dev have the same three files as 3.8.3.

4.0.0-beta.4 has no `TinkerTransactionGraph`; its column was measured on copies of the programs with the class renamed to `TinkerStorageGraph`.

## What held

3.8.3, 8 threads:

| check | result |
|---|---|
| 4,581,886 committed increments of one property | value 4,581,886 |
| 4,862,581 committed transfers between 10 accounts | total 10,000 of 10,000 |
| remove a vertex while another thread adds the same id, 200,000 rounds, second add committed 198,107 times | vertex absent afterwards 0 times |
| different vertices without an index, and with an index that rarely empties a value | 80,000 commits, every lookup right |

An 8-thread run of random edge adds and removes over 30 vertices left 3 of 13,457 edges without an end in one run and none in two others; the two-thread pairs above show it far more often.

## async-test-lib

[`IndexProbeTest.java`](../probes/tinkergraph/src/test/java/com/example/IndexProbeTest.java) (8 threads, 300 rounds, index compared after every round with `@AfterEachInvocation`) and [`EdgeProbeTest.java`](../probes/tinkergraph/src/test/java/com/example/EdgeProbeTest.java) (8 threads, 200 rounds, 100 pairs of vertices a round, edges checked after every round).

| | agent off | agent, default (run 1) | agent, default (run 2) | agent, default, `detectAll` | agent, `fields=true;collections=true`, 120 s budget |
|---|---|---|---|---|---|
| edges checked / missing a vertex | 295 / 124 | 299 / 47 | 414 / 106 | 428 / 90 | 381 / 83, timed out at 190 of 200 rounds |
| index: rounds with a wrong lookup / `NullPointerException` commits | 4 / 0 | 5 / 1 | 4 / 0 | 3 / 0 | 5 / 0, timed out at 278 of 300 rounds |
| detectors that reported | none | none | none | none | `AtomicityValidator` on the edge probe |
| time per test class | 9 s and 5 s | 5 s | 5 s | 5 s and 4 s | 127 s and 122 s |

Both defects are caught by the invariant checks, with or without the agent. With field weaving `AtomicityValidator` reports `TinkerElementContainer.element` (compound access and check/use windows), `elementId`, `TinkerVertex.inEdgesId`, and an unordered flag publication of `isDeleted`. The last is a real unsynchronised flag (read in the source). `elementId` is written again with the same id by every transaction, a real race with no visible effect here. None of the lines names the missing check in `addEdge` or the index set. No detector reports the index with `collections=true`, although `put` and `removeContainer` are check-then-act sequences on a `ConcurrentHashMap` (the idea is close to #1615).

Two library defects came out of the field run:

- **[#1857](https://github.com/PIsberg/async-test-lib/issues/1857) (P2): memory grows quadratically on virtual workers.** With a 400 s budget the run ended in `OutOfMemoryError` at a heap of 8.1 GiB, on 1.15.0 and on main d49a27768. With `useVirtualThreads = false` the edge probe finished in 27 s on main. [`ClockGrowthTest.java`](../probes/tinkergraph/src/test/java/com/example/ClockGrowthTest.java) reproduces it without TinkerGraph: 40,000 kept objects hold 113 MB on platform threads and 1,613 MB on virtual threads.
- **[#1858](https://github.com/PIsberg/async-test-lib/issues/1858) (P4): the field `isDeleted` is reported as `deleted`.**

The record count of `AtomicityValidator` in these runs (14.0 million) was added to #1637.

## Running it

```bash
cd async-findings/probes/tinkergraph          # JAVA_HOME must be a JDK 21
mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java"
CP="target/classes;$(cat target/cp.txt)"          # ':' instead of ';' on Linux
$J -cp "$CP" com.example.Dangling                 # 1
$J --add-opens java.base/java.util.concurrent.atomic=ALL-UNNAMED -cp "$CP" com.example.Saved    # 2
$J -cp "$CP" com.example.Pairs                    # 1, concurrent; -Dseconds=
$J -Downed=1 -Dcolours=2 -Drounds=300 -Dupdates=200 -cp "$CP" com.example.Index                 # 3
$J -cp "$CP" com.example.FailedCommit             # 4; -Dattempts=
$J -cp "$CP" com.example.Conflicts                # what held; "edges" and -Dthreads=2 for one part
# patch: unzip the 3.8.3 sources jar into SRC, then
#   python -I patch/fix.py SRC/org/apache/tinkerpop/gremlin/tinkergraph/structure target/patch-src
#   javac -proc:none -cp "$CP" -d target/patch-classes target/patch-src/*.java
#   and put target/patch-classes first on the class path (FailedCommit then needs -Dseconds=8 -Xmx4g)
mvn test -Dprobe.agent=                           # @AsyncTest, agent off; plain mvn test for default agent options
```

`mvn test` fails on purpose in `IndexProbeTest` and `EdgeProbeTest`; `ClockGrowthTest` passes and prints the heap, and shows the growth only with `fields=true`.

## Not verified

- Linux and macOS.
- Releases other than 3.7.8, 3.8.3 and 4.0.0-beta.4; `master` was read, not built.
- TinkerGraph behind Gremlin Server, and remote traversals.
- The edge index; only a vertex index was run.
- Whether a save that fails for another reason (full disk) loses the file in the same way: expected from the order of delete and write, not run.
