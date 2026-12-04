# QuestDB 10.2.0: held under concurrent ingestion, schema changes, dedup and materialized views

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. org.questdb:questdb 10.2.0 (latest in Maven Central metadata, read 2026-12-04), PostgreSQL JDBC 42.7.15. Probe `questdb/`, one in-process `ServerMain` on a fresh directory, `--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED`, agent `fields=true;collections=true`, `includes=com.example;io.questdb`, license mock mode.

Picked for severity: QuestDB is a database, so an acknowledged row that is missing, duplicated or aggregated wrongly would be high or critical.

## Held

8 writers, each on its own connection, no async-test-lib (`Plain.java` and `More.java` 3 runs, `Ilp.java` 5 runs):

| Scenario | Checked | Result in every run |
|---|---|---|
| autocommit inserts, WAL table, 1200 per run | rows against acknowledgements | nothing missing or duplicated |
| the same, `BYPASS WAL` table | the same | 632 to 847 acknowledged, the rest refused with `table busy`; rows matched the acknowledged ones |
| beside `add column`, `alter column type`, add and drop column | the same | 1200 / 1200, table never suspended |
| beside `rename table` back and forth | the same | 1036 to 1052 acknowledged, the rest refused with an error; rows matched |
| `dedup upsert keys`, 8 writers sending the same 150 keys, with and without `add column` | one row per key | 150 rows, 150 distinct keys |
| `update set v = v + 1`, 400 updates | final value | 400 |
| two rows per transaction, 800 commits, one reader | odd counts seen, final rows | 0 odd in 66 to 70 reads, 1600 rows |
| materialized view over out-of-order rows (plain, dedup base, beside `add column`) | view against the same query on the base table | 357 of 357 buckets equal, view `valid` |
| new symbols from 8 prepared inserts, 2400 rows | each row's symbol against its own numbers | 0 wrong |
| 8 readers with prepared queries bound to their own key, beside inserts and new columns | rows for another key, counts going backwards | 0 and 0 in 3200 answers |
| HTTP line protocol, 8 senders creating the table and new columns as they go, 1200 lines | missing, duplicated, wrong column values | 0, 0, 0 |

## async-test-lib

`QuestDbProbeTest` (6 threads, 30 rounds, a connection per body execution, server classes woven): **180 acknowledged, 180 rows**, no finding from any detector, 31 s.

### A hang that was the probe's own

The first version kept connections in a `ThreadLocal` and ran 100 rounds. It timed out at 600 s after 21 rounds, with `LivelockDetector` (PROMPT) naming four starved workers. A virtual worker is a fresh thread per body execution, so every execution opened a connection and none was closed. The server's PostgreSQL listener stops accepting at 64 connections by default (`max connection limit reached` in its log); a plain program that opens connections without closing them also stopped making progress there and was killed after 10 minutes, and `DriverManager.setLoginTimeout(15)` did not end the wait. Why the probe got as far as 128 rows before stalling was not established. The detector's report that workers made no progress was right; nothing is filed.

## Not verified

- Crash and restart durability, replication, and any multi-node setup.
- ILP over TCP or QWP, the REST query API, Parquet partitions, `detach` and `drop partition` beside writers.
- Linux and macOS; only Windows was run.
- Materialized views with refresh modes other than the default.

## Also this iteration

#1793, #1796, #1797, #1800, #1805 and #1806 were open at the start.
