# RocksDB 11.14.0 (rocksdbjni): optimistic and pessimistic transactions held under concurrent writers

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. org.rocksdb:rocksdbjni 11.14.0, from Maven Central metadata, read 2026-12-04. Probe `rocksdb/` has no async-test-lib-woven test this iteration (see Not verified): `Plain.java` and `Txn.java` are plain command-line probes, run directly, no agent.

Picked for severity: RocksDB is the embedded storage engine inside Kafka Streams, Flink's state backends, CockroachDB and many others; a lost update or a torn batch there would be critical for every one of them.

## RocksDB: held

One RocksDB instance per test, N threads released together on a barrier, several rounds each:

| What | Writers | Rounds | Outcome |
|---|---|---|---|
| plain `get` then `put` on one counter key, no transaction | 1 (control) | 20 | 0 lost |
| same, no transaction | 4 | 50 | 111 of 200 increments lost |
| same, no transaction | 8 | 30 | 112 of 240 increments lost |
| a `WriteBatch` of two puts, committed as one write | 1, 4, 8 | 20 to 50 | 0 of any round with only one of the two puts landing |
| `OptimisticTransactionDB`: read-modify-write one key through `getForUpdate` | 4 | 50 | 133 of 200 attempts conflicted and were refused; the final value matched exactly the count that did not conflict |
| `OptimisticTransactionDB`, more contention | 8 | 30 | 104 of 240 conflicted; final value matched exactly the non-conflicting count |
| `TransactionDB` (pessimistic, `getForUpdate` blocks instead of racing) | 4, 8 | 50, 30 | 0 lost (200 of 200, 240 of 240) |
| a reader holding one `Snapshot` while N writers kept incrementing underneath, 20 reads per snapshot | 4, 8 | 50, 30 | 0 reads through one snapshot ever disagreed with the value at the moment the snapshot was taken |

The first row is not a defect: plain `get`/`put` makes no atomicity promise across the two calls, and the result is exactly the lost-update race a user introduces by skipping RocksDB's own mechanisms for it (a merge operator, a transaction, or an external lock). It is here as the control that shows the harness can see a real race when nothing protects against it, so the zero counts below it mean something.

## async-test-lib

Not run against this library this iteration. A `@AsyncTest` body using `OptimisticTransactionDB` crashed the forked Surefire JVM (exit `-1073740791`, "The forked VM terminated without properly saying goodbye") on this JDK 27/Windows setup. The crash reproduced with the agent's `includes=` narrowed to `com.example` only, and reproduced again with the `-javaagent` argument removed entirely, so it is not attributable to async-test-lib or its agent; it looks like a RocksDB JNI/Surefire-fork interaction on this platform, not investigated further.

## Not verified

- Everything above ran without async-test-lib or the agent attached (see the crash above); no detector saw any of it.
- Column families, compaction, write-ahead log recovery, `TransactionDB` deadlock detection, and multi-key transactions.
- Other platforms; the Surefire-fork crash may be Windows- or JDK-27-specific.

## Also this iteration

#1793, #1796 and issue #1786 were still open at the start of this iteration.
