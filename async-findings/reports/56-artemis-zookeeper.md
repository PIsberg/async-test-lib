# Artemis 2.57.0: duplicate detection lets concurrent duplicates through (high, known upstream for transactions); ZooKeeper 3.10.0 held. Two async-test-lib P1 defects (#1760, #1761)

Build: async-test-lib and async-test-agent **1.15.0** from Maven Central. JDK 27.0.1.1, Windows. artemis-server and artemis-core-client 2.57.0 (groupId `org.apache.artemis`), zookeeper 3.10.0, snappy-java 1.1.10.12, read from Maven Central metadata 2026-12-03. Probes `artemis/` and `zookeeper/`, agent `fields=true;collections=true`, `includes=com.example;<library package>`, license mock mode.

Picked for severity: a broker that delivers a job twice, and a coordination service whose version check lets two writers win.

## Artemis: the same duplicate id is delivered more than once [high]

Embedded broker, in-VM client, persistent journal. Eight sessions send a message carrying the same `_AMQ_DUPL_ID`.

Under `@AsyncTest` (`ArtemisDuplicateProbeTest`, 8 x 50 = 400 bodies, transacted sends): 220 commits succeeded for 50 ids, and all 50 ids were delivered more than once.

Without async-test-lib or the agent (`artemis/plain/DuplicateRace.java`, 50 ids, 8 senders each, 5 runs per row):

| Mode | Delivered for 50 ids | Ids delivered more than once | Most copies of one id |
|---|---|---|---|
| transacted, send and commit one session at a time (control) | 50 | 0 | 1 |
| transacted, all send before any commits | 400 | 50 | 8 |
| transacted, common start, no other coordination | 366 to 377 | 49 to 50 | 8 |
| auto-commit, one after another (control) | 50 | 0 | 1 |
| auto-commit, at the same time | 55 to 59 | 1 to 5 | 4 to 7 |

Cause, read in the 2.57.0 sources and still the same line on main: `PostOfficeImpl.checkNotBridgeDuplicateID` calls `cache.contains(id)` and then, separately, `cache.addToCache(...)`. In a client transaction the id is added only after the commit is stored, and nothing checks it again at commit. The bridge path beside it uses the synchronized `atomicVerify`.

Upstream: the transacted case is open as [ARTEMIS-6366](https://issues.apache.org/jira/browse/ARTEMIS-6366) (reported 2026-11-13, not fixed on 2026-12-03). It does not mention the auto-commit case, and my JIRA searches showed no issue that does. Not reported upstream.

Why it matters: duplicate detection is what makes a retried send safe. Two retries of one job that overlap are both accepted.

## Artemis: the rest

`ArtemisCompetingProbeTest` (8 x 25 = 200 bodies): each body commits five sends, then competes to consume, rolling one attempt back every third time. 1000 sent, 1000 consumed, 0 lost, 0 committed twice.

Two things stopped this probe at first, and neither is a broker defect:

- #1760 below.
- This machine's disk is 93% full, and Artemis by default stops granting producer credits above 90%. The block starts at the first disk scan, so only the slower instrumented runs hit it, which looked like an instrumentation hang until a run with `setMaxDiskUsage(-1)` passed under the full agent. Both probes now set it.

## ZooKeeper: held

`ZooKeeperCasProbeTest` (8 x 50 = 400 bodies, standalone server in the JVM, one client per lane):

| Check | Result |
|---|---|
| one winner per contended node name | 50 created, 350 refused, 50 nodes |
| version-checked increments | 400 succeeded, counter 400 |
| two-node transfer in `multi` | 400 transfers, 9600 + 400 |
| sequential node names | 400 distinct |

About 1600 version-check retries, nothing thrown, no detector report. One run of the final probe, plus one earlier run with the same numbers that failed only on deleting the temp directory.

## async-test-lib: releasing many permits hangs the test [P1, #1760]

`ClientProducerCreditsImpl.close()` releases `Integer.MAX_VALUE / 2` permits. The agent's hook records one event per permit. `LargeReleaseTest` (no Artemis):

| Permits in one release | 1.15.0 |
|---|---|
| 1,000 | 0 to 2 ms |
| 1,000,000 | 79 to 92 ms |
| 10,000,000 | 469 to 543 ms |
| 1,073,741,823 | test times out after 20 s |
| 1,073,741,823, `excludes = DetectorType.SEMAPHORE` | 0 to 6 ms |

Same on main f8d67b0f6. The Artemis probes run with the semaphore detector excluded.

## async-test-lib: a wrapped rethrow reported as swallowed [P1, #1761]

`InVMConnection.write:248` is `catch (InterruptedException e) { throw new ActiveMQInterruptedException(e); }`, and both interrupt detectors (FACT) said it neither rethrows nor restores. `WrappedInterruptTest` (no Artemis): the same inner catch is silent alone and inside try/finally, and reported when an outer try catches `RejectedExecutionException`. Same on main.

## What this says

One high finding in Artemis, already half known upstream: transacted duplicates are ARTEMIS-6366, concurrent auto-commit duplicates are not in it. ZooKeeper held. async-test-lib could not run the Artemis probes as written because of #1760, and the one interrupt finding it made there is wrong (#1761). It reported nothing about the duplicate check itself; the probe's own assertion found it.

## Not verified

- JDK 27 on one Windows machine.
- Artemis: only the in-VM core client. JMS, AMQP, clustering, bridges, XA, paging, failover and a fixed build were not probed.
- ZooKeeper: standalone server only, no ensemble, no leader change, no session expiry, no watches.
- `Semaphore.acquire` with many permits was not timed; it shares the loop in the source.
