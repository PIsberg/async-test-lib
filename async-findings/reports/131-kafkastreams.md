# Kafka Streams 4.4.0: exact counts under rebalance and thread churn; close() slow with peers; one stall after a StreamThread interrupt

Build: `org.apache.kafka:kafka-streams` 4.4.0 (latest on Maven Central) with `kafka-clients` 4.4.0 and an embedded single-node KRaft broker (`spring-kafka-test` 4.2.0 `EmbeddedKafkaKraftBroker`, no Docker; `transaction.state.log.replication.factor=1` is needed or EOS never initialises), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/kafkastreams](../probes/kafkastreams). Agent: `includes=com.example;org.apache.kafka.streams`, default, with `fields=true;collections=true`, and each alone.

Picked for severity: the stream processor behind many pipelines; state stores, exactly-once (EOS v2), interactive queries and rebalances all share a few thread-owned objects, and a lost or doubled count is silent data corruption.

## Result

No wrong result was observed. A count topic (`groupByKey().count()`, store `counts`, 6 partitions, `exactly_once_v2`, one standby) is checked by draining the output topic with a `read_committed` consumer and requiring every key to reach its exact total.

| Probe | Setup | Result |
|---|---|---|
| `singleInstanceExact` | 1 instance, 4 stream threads, 20,000 records over 50 keys, 4 threads reading the store | counts exact; 29,967 to 60,788 store reads, 0 went backwards |
| `rebalanceExact` | instance A, B joins mid-stream, A closes, 30,000 records | exact |
| `closeRace` | 5 rounds, 4 threads call `close(30s)` at once, then `cleanUp()` | all 4 returned true, state NOT_RUNNING, exactly one transition to NOT_RUNNING each round |
| `dynamicThreads` | 4 callers add and remove stream threads at random for 20 s, 40,000 records | thread count always equal to 1 + added - removed (84/82, 71/58, 32/24); counts exact once drained (see below) |
| `instanceChurn` | 6 starts and 6 closes of instances (1 or 2 threads) next to one that stays, 40,000 records | exact (twice) |
| `punctuatorStore` | Processor API, wall-clock punctuator forwards the whole store every 200 ms while `process` updates it and a thread queries it | 20,000 of 20,000, 0 regressions |
| `interruptStorm` | 40 random `Thread.interrupt()` calls on StreamThreads, `REPLACE_THREAD` handler, 40,000 records | exact in 8 of 10 runs; 2 of 10 stalled (below) |

`dynamicThreads` failed once at the 90 s drain mark with 37,472 and once with 39,137 of 40,000; after waiting it reached 40,000 exactly. That is slow, not lost: with a rebalance every 150 ms the output arrives late.

## Observations

1. **Stall after interrupting a StreamThread (2 of 10 runs, plain Java, agent off).** After 40 interrupts every replaced thread was live but the three threads stayed in state CREATED with 0 tasks, `KafkaStreams.state()` stayed REBALANCING, and the output stopped at 19,000 and 23,000 of 40,000 for the 270 s I waited. The broker group was Stable with all 6 partitions assigned to the live consumers, and `replaced` was 55 for 40 interrupts in one run. The log shows `IllegalStateException: Thread got interrupted. This indicates a bug` (`TaskManager` line 744), `Received interrupt while awaiting InitProducerId`, `KafkaException: User rebalance callback throws an error`, and for every killed thread `Interrupted while joining ioThread` and `Failed to close coordinator`; a dead thread's `kafka-producer-network-thread` was still alive afterwards. Kafka itself calls an interrupt of a StreamThread a bug, so I do not call this a defect. Root cause not isolated, no patched control; not known upstream (no JIRA hit).
2. **`close(Duration.ofSeconds(30))` returned false for 5 of 6 closes** (3 of 6 in the first run) while two other instances in the same JVM were rebalancing; a second `close(90s)` returned true 11.4 to 12.7 s later, so the total was about 42 s. State was PENDING_SHUTDOWN throughout and `findDeadlockedThreads` was not reached. With the app alone it closed in time. I did not determine whether the time goes to the leave-group rebalance or to something the thread holds.
3. **Read, not run:** `TaskManager.maybeLockTasks:1938`, `StoreChangelogReader.committedOffsetForChangelogs:807` and `endOffsetForChangelogs:839` catch `InterruptedException` without restoring the flag, in 4.4.0, although KAFKA-20403 ("InterruptedException swallowed without restoring thread interrupt flag in multiple classes") lists fix version 4.4.0. `maybeLockTasks` only runs with processing threads enabled; the other two run on the state updater thread. Not provoked into a visible failure.

## Upstream search

JIRA read-only (`issues.apache.org/jira`, project KAFKA, component streams): KAFKA-5697, KAFKA-5833, KAFKA-20403 (interrupt flag; 4.4.0), KAFKA-20873 (`removeStreamThread` deadlock with a concurrent `REPLACE_THREAD`; fixed in 4.4.1, 4.3.2, 4.2.3; my `dynamicThreads` used no replace handler, so it does not exercise that), KAFKA-16600 (duplicate PENDING_SHUTDOWN transition message). Nothing found for observations 1 and 2.

## async-test-lib

`queryUnderLoad`: 4 workers x 40 rounds reading one shared, running `KafkaStreams` store (`all()` iterator), `detectAll = true`.

| Agent | Reported |
|---|---|
| off | nothing to report |
| default | no findings |
| `fields=true` alone | no findings |
| `collections=true` alone, and `fields=true;collections=true` | `AtomicityValidator` PROMPT; `InterruptMonitor` and `InterruptSwallowingDetector` PROMPT naming `TaskManager.maybeLockTasks:1938`, `StoreChangelogReader.endOffsetForChangelogs:839` and `committedOffsetForChangelogs:807` (observation 3); `SharedCollectionDetector` PROMPT on `LinkedList`, `HashSet` and `FixedOrderMap` read by 2 to 5 threads; `ThreadLeakDetector` VERDICT on the four StreamThreads of my fixture, which are still alive at the end of the run by design |

The interrupt findings need `collections=true`; the changelog says the same ("With `collections=true` the new `InterruptHandlerWeaver`"), so I filed nothing. None of the observations 1 and 2 was reported by any configuration; neither is a confirmed defect, so no detection issue is drafted. Stall and slow close are not visible to a stress-run detector because they happen across a rebalance, outside the run's workers. Main was not run.

## Running it

```bash
cd async-findings/probes/kafkastreams
export JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"   # JDK 21; PATH java may be newer
mvn -B -q test -Dprobe.agent= -Dtest='StreamsProbeTest#singleInstanceExact+rebalanceExact+closeRace'
mvn -B -q test -Dprobe.agent= -Dtest='StreamsProbeTest#interruptStorm+punctuatorStore'   # stalls in about 1 run of 5
mvn -B -q test "-Dprobe.opts=fields=true;collections=true;" -Dtest='StreamsProbeTest#queryUnderLoad'
```

Allow 100 to 400 s for `interruptStorm`, `dynamicThreads` and `instanceChurn`; stray state dirs land in the OS temp dir as `ks-*`.

## Not verified

- The cause of the stall (observation 1) and of the slow close (observation 2); whether the stall needs the interrupt to land in `initTransactions`; at-least-once mode; multiple brokers and network faults; global tables, windowed and session stores, suppress, foreign-key joins; static membership; Linux; async-test-lib main.
