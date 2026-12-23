# 81. Apache RocketMQ 5.5.1: compacting a topic while it is written loses the newest values of its keys (CRITICAL)

Build: async-test-lib and async-test-agent 1.15.0 (Maven Central). `rocketmq-broker`, `rocketmq-namesrv` and `rocketmq-client` 5.5.1 (the latest release on Maven Central and the latest GitHub release, `rocketmq-all-5.5.1`). Source read at that tag. Linux (WSL, Ubuntu 22.04), Temurin 21.0.12.1: the broker refuses writes on this machine's Windows disk, which is 93 % full. Probe: [probes/rocketmq](../probes/rocketmq/). Agent: `fields=true;collections=true;includes=com.example;org.apache.rocketmq.client;org.apache.rocketmq.store`.

Picked for severity: a message broker promises that an acknowledged message is not lost. A compacted topic (`cleanup.policy=COMPACTION`) promises less, but still that the newest value of every key stays. `enableCompaction` is on by default.

## Result

One name server and one broker in the test JVM. Eight threads write keyed messages with rising versions to a compacted topic with 2 queues: 3,200 keys, half of them written once at the start and never again, the rest updated for the whole run. Then a new consumer reads the topic from the beginning and compares each key with the last version the producer got `SEND_OK` for. No restart, no failure injected, released jars.

Compaction interval 1 s (the default is 15 minutes; shortening it only makes more rounds):

| run | writes for | acknowledged sends | keys missing | keys older than acknowledged | missing after one clean restart |
|---|---|---|---|---|---|
| plain, `Compact` | 300 s | 1,359,094 | 1,600 | 711 | 2,561 |
| plain, with prints added | 120 s | 580,251 | 800 | 483 | 1,600 |
| `@AsyncTest`, default detectors | 200 s | 764,389 | 798 | 800 | not read |
| `@AsyncTest`, `detectAll` | 200 s | 670,223 | 799 | 290 | not read |
| plain, with prints added | 120 s | 608,260 | 0 | 0 | 0 |
| plain, with prints added, two runs | 100 s each | 512,375 and 516,485 | 0 and 0 | 0 and 0 | 0 and 0 |

4 of 7 runs lost data. 800 is about what one queue holds of the 1,600 keys written once, which fits a queue losing its whole compacted head at once. Nothing is reported to a producer or a consumer. The broker logs only `move file ... failed` with `NoSuchFileException` in a later round, and runs without loss can log that line for a consume queue file too. After a restart more keys are gone, not fewer. Two runs with a 3 s interval and 40 s of writes lost nothing.

## Cause (read from source, then confirmed by patches)

`CompactionLog.replaceFiles` (store/src/main/java/org/apache/rocketmq/store/kv/CompactionLog.java:707) swaps the compacted files into the live log like this, holding only `readMessageLock`:

```java
dest.getMappedFiles().clear();                    // line 742
dest.getMappedFiles().addAll(src.getMappedFiles());
```

and `replaceCqFiles` does the same to the consume queue (lines 780 and 781). A writer holds only `putMessageLock`. In `asyncPutMessage` it asks `tpLog.isEmptyOrCurrentFileFull()` (line 394), and between the two statements the answer is yes. `roll()` then asks the `MappedFileQueue` for a next file, which on an empty queue is the file at offset 0 (MappedFileQueue.java:327). That is the file name of the compacted head. The writer maps it and writes from position 0, over the records every earlier round had kept. The list is a `CopyOnWriteArrayList`, so each call is thread safe and the pair is not.

The same method has a second window: it copies the files it did not compact into the new list, destroys the old ones, and only then clears the live list, so a file a writer rolls in between is dropped from the list.

Observed with prints added and nothing else changed (`patch/instrument.py`):

- in three further runs (261 rounds) a writer found the live log empty twice, and one rolled file was dropped from the list; neither sighting ended in a file at offset 0, and nothing was lost
- in a run that lost data, the live list of one queue held `[0, 124476000, 0, 1012000, 2024000]`: a second file at offset 0, listed after the writer's newest file

Then with a 20 ms sleep between `clear()` and `addAll()`, so that the window is met in almost every round (2 s interval, 40 s of writes):

| build | rounds | writer found the log empty | keys missing | after one clean restart |
|---|---|---|---|---|
| sleep | 24 | 23 (23 new files at offset 0) | 1,743 | broker does not start: `log file mismatch with consumeQueue file` |
| sleep | 20 | 18 | 1,650 | 2,383 missing |
| sleep, swap held under `putMessageLock` | 20 | 0 | 0 | 0 missing |

The candidate fix (`patch/swap-under-put-lock.py`) takes `putMessageLock` in `replaceFiles` from the first copy of the live list until both lists are filled again. Without the sleep, under `@AsyncTest` for 200 s, twice: 756,291 and 671,653 acknowledged sends, 127 and 129 rounds, 0 empty sightings, 0 keys missing, 0 older.

The fix is the smallest that shows the cause. It keeps the put lock while old files are destroyed, and the put path runs on the commit log dispatch thread, so replacing the list in one step would be the better change. Its cost was not measured.

## Upstream

Searched the apache/rocketmq issues and pull requests on 2026-12-04 for `compaction replaceFiles`, `compaction concurrent roll lost messages`, `compaction MappedFileQueue race`, `compacted topic message lost`, `compaction consume offset missing messages` and `CompactionLog`: no report of this. Nearby and different: #11439 (a round interrupted in the scratch folder leaves files the next round reuses, fix open in #11440) and #10831 (offset map hash index). `CompactionLog.java` on `develop` (b58f191ff, 2026-12-03) is the same as in 5.5.1.

Reported upstream on 2026-12-06 as [apache/rocketmq#11675](https://github.com/apache/rocketmq/issues/11675), see [the upstream reports list](../upstream-reports.md).

## What held

All against the released 5.5.1 jars, one broker, no async-test-lib.

| scenario | result |
|---|---|
| push consumers joining and leaving under 4 producers | 41,363 sent, 0 never delivered, 15 delivered twice |
| orderly consumers joining and leaving | 29,740 sent, 0 skipped ahead, 0 concurrent in one queue |
| every message fails twice | 300 of 300 succeed in the end |
| 1,200 delayed messages from 8 threads | 0 lost, 0 early by more than 1 s |
| 800 transactions, half committed at once or by check | 400 of 400 delivered, 0 rolled back ones delivered |
| pop consumers joining and leaving | 22,035 sent, 0 never consumed |
| pop and push consumption across 4 broker restarts | 29,900 and 29,328 sent, 0 never consumed |
| 3,000 timer messages, and 3,000 delay level messages, across 2 restarts | 0 lost, 0 early |
| 400 undecided transactions across a restart | 400 delivered after the check committed them |
| `recallMessage` 3 s down to 10 ms before the slot, under up to 64 other senders (1,953,414 sends), and across a restart | 8 variants, 300 of 300 recalls accepted and none of those delivered |
| compacted topic, broker in its own process, 4 SIGTERM restarts during writes (`Processes`) | 3 completed runs, 0 keys missing (93,997 to 166,484 sends) |

## async-test-lib

The two `@AsyncTest` runs of [RocketmqProbeTest](../probes/rocketmq/src/test/java/com/example/RocketmqProbeTest.java) reproduce the loss, caught by its ordered assertion. No detector reports the cause, and none was expected to: both list calls are thread safe, and what breaks is that the two are not one step.

InterruptMonitor reported one FACT finding in both runs: `MQClientInstance.updateTopicRouteInfoFromNameServer` catches `InterruptedException` and neither rethrows it nor restores the flag. The source says the same (MQClientInstance.java:1017, it only logs). `detectAll` added no other finding. No new async-test-lib defect.

## Running it

```bash
cd async-findings/probes/rocketmq
mvn -B test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
bash run-wsl.sh <linux java 21> Compact -Dseconds=300 -DcompactEvery=1000 -DwritesOnly=true -Druns=1
bash run-test-wsl.sh <linux java 21>                       # the @AsyncTest probe
bash patch/build.sh <rocketmq at rocketmq-all-5.5.1> instrument.py wide widen
PATCH=target/wide bash run-wsl.sh <linux java 21> Compact -Dseconds=40 -DcompactEvery=2000 -DwritesOnly=true -Druns=1
```

Two things an embedded broker needs that the start scripts do for you: the system property `rocketmq.remoting.version`, without which the name server drops every topic from the first registration, and a disk under 90 % full.

## Not verified

- The loss rate at the default 15 minute interval. Each round has the window once per queue, so it will be hit far less often, and one hit takes the same data. At 1 s without the sleep, the window was seen 2 times in 261 rounds in the runs where it was counted and nothing was lost.
- Windows, a master and slave pair, and RocksDB consume queues.
- Restarts inside one JVM (`Compact` without `writesOnly`) lost keys in 3 of 6 runs (128, 844 and 800), one run could not restart the broker, and compaction logged `newLimit > capacity` in one invocation. Threads of the stopped broker can outlive it there, so none of this is claimed as a restart defect.
- Two further runs of `Processes` failed while reading (`seekToBegin`: request to the broker not sent). The cause was not determined.
- The consume queue half of the swap on its own.

## Also this iteration

The producer's `autoBatch` accumulator in 5.5.1 was read for the same kind of fault. What stood out (hold size leaks, other callers of a failed batch, stranded messages) is already reported and fixed upstream (#11537, fixed by #11538 on 2026-11-25, after the 5.5.1 release); #10935 is still open. None of it was reproduced here.
