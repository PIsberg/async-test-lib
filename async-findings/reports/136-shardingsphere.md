# ShardingSphere JDBC 5.5.3: concurrent DDL through one shared DataSource corrupts shared state (lost tables, duplicate keys, a hang); an interrupted caller gets a short result (known upstream)

Build: `org.apache.shardingsphere:shardingsphere-jdbc` 5.5.3 (latest on Maven Central and on GitHub releases, 2026-02-28) with its feature modules (`sharding-core`, `standalone-mode-*`, `encrypt-core`, `readwrite-splitting-core`) at 5.5.3, H2 2.5.252, HikariCP 7.1.0, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Standalone mode (the default, in-memory repository), two H2 storage units, `t_order` sharded by `user_id` over databases and `order_id` over tables, Snowflake keys. Probe: [probes/shardingsphere](../probes/shardingsphere). Agent: `includes=com.example;org.apache.shardingsphere`, alone and with `fields=true;collections=true`.

Picked for severity: the data source routes every statement of an application that shards; a lost sharding rule or a duplicated key sends rows to the wrong place. The documented thread-safety statement was not found (the ShardingSphereDataSource is used from many threads in every JDBC deployment); DML and transactions were checked first.

## Result

| Probe | Setup | Result |
|---|---|---|
| `ShardTest` | 8 workers x 100 rounds, local transaction over both shard databases (commit or rollback), autocommit insert, multi-shard count, one shared datasource | 1,866 of 1,866 rows, 1,066 of 1,066 transactional rows, 0 failures, in all three agent configurations. No defect |
| `Close` | 8 threads querying, `close()` after 500 ms, 3 runs | `close()` 11 to 13 ms, every worker ended, 8 `SQLException` after the close, no hang |
| `Ddl` | 1 thread, 30 x (create, insert, count, drop) of a single table | 30 of 30 |
| `Ddl` | 16 threads x 20, same cycle plus an insert into `t_order` | about 212 to 222 of 320 cycles complete; 94 to 105 fail with `TableNotFoundException` on the insert right after the thread's own `CREATE TABLE`; 1 to 8 `ConcurrentModificationException`; occasional `NullPointerException`; 1 to 6 writes to `t_order` fail |
| `Ddl` | same, whole cycle under one lock (`-Dlockall=true`), 2 runs | 160 of 160, 0 errors |
| `Ddl3` | 2 threads, the `CREATE TABLE` calls serialised by a lock, each then inserts into its own table | 3 of 3 runs: the table created first is unknown to the metadata for good (insert and a retry 1 s later both `TableNotFoundException`); the second thread's tables work |
| `KeyDup` | 8 threads x 3,000 autocommit inserts, one more thread creating and dropping single tables | 282 and 286 duplicate-key rejections of 24,000 inserts, plus 9 and 12 writes sent to storage as `t_order` ("Table T_ORDER not found") |
| `KeyDup` | same without the DDL thread | 0 of 24,000 |
| `KeyDup` | same, `SnowflakeKeyGenerateAlgorithm` patched to hold its state in statics | 0 and 0 duplicates in 2 runs (the 11 and 14 `T_ORDER` failures remain) |
| `Interrupt` | one thread, interrupt flag set, `SELECT order_id FROM t_order` (2 storage units, 40 rows) | 20 rows, no exception, flag restored. Without the flag: 40 |
| `Interrupt2` | interrupt arrives 150 ms into a slow second shard | select returns 20 of 40 rows, no exception; an `UPDATE` reports 20 affected of 40 on the first run, 40 on another (the work itself runs) |
| `Interrupt` with `ExecutorEngine` patched to throw | same | `SQLException: interrupted while waiting for execution groups`, flag kept |

Hang: with `fields=true;collections=true`, 2 of 4 `DdlTest` runs (8 workers x 25 cycles) did not finish in 120 s and 290 s; the others took 28 s. A `jstack` of one hung run at 118 s: three `async-test-worker` threads RUNNABLE with about 110 s of CPU each, in `TreeMap.getCeilingEntry` and `TreeMap.getEntry`, called from `MemoryRepository.getChildrenKeys:49` and `MemoryRepository.delete:83`. Without the agent: 1 of 24 plain `Ddl` runs (16 threads x 20) hit the 100 s timeout (the others took 15 to 20 s); I did not dump that one, so I did not confirm the same loop. With `MemoryRepository` patched: 0 of 10.

### What is wrong, by cause

- **`MemoryRepository.metaDataSortedMap` is a plain `TreeMap`** (`standalone-mode-repository-memory`, the default repository), written by every `CREATE TABLE` and `DROP TABLE` (version persist, delete) and read by `getChildrenKeys`, `query` and `isExisted`. Unsynchronised concurrent `put` and `remove` on a `TreeMap` can corrupt the tree; the spinning threads above are the classic result. The `NullPointerException: Cannot read field "left" because "r" is null` seen in two `DdlTest` runs fits the same corruption. Replacing it with `ConcurrentSkipListMap` (`patch/MemoryRepository.diff`) gave 0 hangs in 10 runs; the other errors in the table remained, so it is one of several structures.
- **`SingleMutableDataNodeRuleAttribute.put`** calls `singleTableDataNodes.computeIfAbsent` on a `HashMap`, `configuration.getTables().add` on a `LinkedList` and `getLogicTableNames().add` on a `CaseInsensitiveSet`, from whichever thread runs the `CREATE TABLE` (`CreateTablePushDownMetaDataRefresher.refresh:50`). The `ConcurrentModificationException` stack ends at `HashMap.computeIfAbsent` there. Making `put`, `remove` and `findTableDataNode` `synchronized` did not remove the `TableNotFoundException` (103 of 240 and 99 of 240 cycles), so the lost tables have another cause that I did not find. `Ddl4` to `Ddl6` show it needs real overlap: strictly sequential DDL from two threads, or two connections opened early, loses nothing.
- **A rule rebuild resets the Snowflake generator.** Every single-table DDL rebuilds the database's rules (`DatabaseRuleConfigurationManager.refresh` to `MetaDataContextsFactory.createByAlterRule`), which builds a new `SnowflakeKeyGenerateAlgorithm` with its own `sequence`, `lastMillis` and `sequenceOffset`. A statement that started on the old rule keeps using the old instance, so two instances with the same worker id generate in the same millisecond with the same sequence. Holding the state in statics removed all 568 observed duplicates (`patch/SnowflakeKeyGenerateAlgorithm.diff`, 0 and 0 in two runs). With a primary key the second insert is rejected; without one both rows are stored.
- **Writes sent as `t_order`**: during a rebuild a statement is routed with no sharding rule and goes to storage unrewritten (H2: "Table T_ORDER not found"). 9 to 14 of 24,000 here. If a physical table of that name existed it would be written unsharded. Not root-caused.

An `@AsyncTest` (`DdlTest`, 8 workers x 25, one datasource, create, insert, drop, insert into `t_order`) shows the full set at once. Agent off, one run: 141 cycles ok, 8 lost tables, 176 inserts failing with "Table or view 't_order' does not exist" (the sharded table itself gone from the metadata for the rest of the run), `ArrayIndexOutOfBoundsException` (Index 16, 24, 32 out of bounds), `NullPointerException: Cannot read field "next" because "this.next" is null` (a corrupted `HashMap`), 5 `ConcurrentModificationException`. Counts differ widely between runs (ok from 0 to 171 of 200), because the first corruption decides the rest.

### Interrupt handling (known upstream)

`ExecutorEngine.getGroupResults` (infra-executor, line 119) catches `InterruptedException`, restores the flag and carries on with the loop, so every remaining `Future.get()` throws at once and its result is dropped; the method returns the first group's results and no error. A multi-shard `SELECT` or `UPDATE` then returns half the rows or half the update count. Reproduced agent-free (`Interrupt`, `Interrupt2`) and in an `@AsyncTest` (`InterruptTest`, 4 workers x 50 rounds, each worker interrupting itself): short results in 162, 140 and 53 of 200 rounds under agent off, default and full (it depends on whether the second group has already finished). `MetaDataLoader.load` has the same pattern (restore, no rethrow) at line 72; I could not provoke it (`MetaInterrupt` with the flag set before building the datasource gave correct metadata).

## Upstream search

`gh search issues --repo apache/shardingsphere` (read only), terms "InterruptedException", "ExecutorEngine interrupt", "concurrent DDL", "create table concurrently", "single table concurrent", "SingleRule thread safe", "ConcurrentModificationException", "snowflake duplicate", "ShardingSphereDataSource thread safe", "SingleMutableDataNodeRuleAttribute".

- The interrupt defect is known: [apache/shardingsphere#39399](https://github.com/apache/shardingsphere/issues/39399), "ExecutorEngine silently returns partial results when the executing thread is interrupted", opened 2026-08-10, closed 2026-08-11 by PR 39400. 5.5.3 (2026-02-28) predates it, so the fix is unreleased; I did not check master. The write-up there names the same lines and the 2023 Sonar sweep that split the catch.
- The concurrent DDL findings: no matching issue found. Old `ConcurrentModificationException` issues (#12514, #12806, #17767) are about proxy startup and concurrent `CREATE DATABASE`, all closed. This is not a statement that none exists.

Reported upstream on 2026-12-07 as [apache/shardingsphere#40599](https://github.com/apache/shardingsphere/issues/40599) (the Snowflake duplicates; the other DDL findings offered there), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

| Agent | `ShardTest` (no defect) | `DdlTest` (defect) | `InterruptTest` (defect) |
|---|---|---|---|
| off | 16 s, correct | 141 ok of 200, corruption as above | 162 of 200 short |
| default | 20 s, `AtomicityValidator` PROMPT on per-call parser objects (`InsertStatement.*`, `ColumnSegment.columnBoundInfo`, `SelectStatement.with`), the known shape of #1871 | the same PROMPT plus `YamlShardingSphereColumn.*` and `ComputeNodeInstance.workerId`; nothing about a shared collection; 171 ok | `AtomicityValidator` PROMPT only; 140 of 200 short |
| `fields=true;collections=true` | 34 s, `SharedCollectionDetector` PROMPT (read-mostly `LinkedList`) | `SharedCollectionDetector` PROMPT "Concurrent Write Violations (data corruption risk)": `LinkedHashMap` written from 8 threads (8 writes), `LinkedList` from 8 threads (348), `TreeMap` from 8 threads (1,574); `AtomicNonAtomicUpdateDetector` PROMPT on an `Atomic@3`; 2 of 4 runs hung | nothing about the interrupt; 53 of 200 short |

The three corrupted structures are named by JDK class only; #1721 (closed) asks for the site and I did not check whether main prints it. Under the default agent nothing points at the corruption: `collections=true` is needed (see draft issue 2). Nothing in any configuration reports the interrupt handler that restores the flag and keeps looping (draft issue 1), the generator that is rebuilt while the old one is still in use (draft issue 3), or the lost table. A fourth observation: the hung full-agent runs exceeded 120 s against 28 s for the finished ones, and the agent-free hang was 1 of 24; I did not measure whether the agent widens the window.

## Running it

```bash
cd async-findings/probes/shardingsphere
export JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"   # PATH java may be newer
mvn -B -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/test-classes;$(cat target/cp.txt)"           # use : instead of ; outside Windows
"$JAVA_HOME/bin/java" -cp "$CP" com.example.Interrupt     # expected=40 normal=40 interrupted=20
"$JAVA_HOME/bin/java" -cp "$CP" com.example.Interrupt2    # a real mid-flight interrupt
"$JAVA_HOME/bin/java" -Dthreads=16 -Dper=20 -cp "$CP" com.example.Ddl                  # corruption
"$JAVA_HOME/bin/java" -Dthreads=8 -Dper=20 -Dlockall=true -cp "$CP" com.example.Ddl   # control: clean
"$JAVA_HOME/bin/java" -Dddl=true -cp "$CP" com.example.KeyDup   # duplicate keys; -Dddl=false: none
mvn -B test -Dtest=DdlTest                                # add -Dprobe.agent= for agent off
```

The three patches in `patch/` are unified diffs of the 5.5.3 sources (from the `-sources` jars). To use one, apply it to the source file, compile it with the module classpath plus Lombok (`javac -processorpath lombok.jar`) into a directory and put that directory first on the classpath. Scratch sources and logs were under `C:/dev/tmp/ss-*`.

## Not verified

- Why tables are lost under overlapping DDL (the unsynchronised `HashMap`, `LinkedList` and `TreeMap` are demonstrated, but fixing them one at a time did not clear `TableNotFoundException`); whether the agent-free hang is the same `TreeMap` loop; the `NPE left/right` with the patch applied.
- Cluster mode (ZooKeeper, Etcd), proxy, encrypt and read-write splitting rules, XA and BASE transactions, distributed id generators other than Snowflake, DistSQL, metadata reload by schema change in storage, a real MySQL or PostgreSQL storage, Linux, async-test-lib main, ShardingSphere master (the #39399 fix and anything newer).
- Whether concurrent DDL through a JDBC datasource is a supported use. The project documents no restriction that I found, but I did not read the 5.5 user manual end to end.
