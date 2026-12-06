# Apache Ignite 2.18.0: one known interrupt defect reproduced (JVM-halting failure handler call), data paths clean

Build: `org.apache.ignite:ignite-core` 2.18.0 (latest 2.x on Maven Central; 3.1.0 is the Ignite 3 line, probed in [ignite3](../probes/ignite3)), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13.1 with the Ignite `--add-opens` list, Windows 11, 16 cores. Probe: [probes/ignite2](../probes/ignite2). Two server nodes in one JVM, TcpDiscovery on 127.0.0.1, persistence off. Agent: `includes=com.example;org.apache.ignite.internal.processors.cache;...datastructures;...job`, alone and with `fields=true;collections=true`.

Picked for severity: a distributed in-memory database and compute grid; a lost update, a leaked lock or a node that halts on an ordinary interrupt is a data-tier outage.

## Result

One defect, already known upstream; nothing new on data paths.

| Probe | Setup | Result |
|---|---|---|
| `invoke` counter | 8 threads x 500, ATOMIC and TRANSACTIONAL, 2 nodes | 4,000 of 4,000 each |
| `replace(k, old, new)` CAS loop | 8 x 500 | 4,000 of 4,000 |
| `putIfAbsent` | 8 x 500 over 500 keys | 500 winners, size 500 |
| Transactions, two keys | PESSIMISTIC/REPEATABLE_READ, OPTIMISTIC/SERIALIZABLE | 800 of 800 commits, both keys 800 |
| Transactions, OPTIMISTIC/REPEATABLE_READ | read then write | x = 100 after 800 commits: lost updates, which is that isolation's documented meaning (no read validation), not a defect |
| `IgniteAtomicLong`, `IgniteAtomicSequence`, `IgniteAtomicReference` CAS | 8 x 500 | 4,000 / 0 duplicate ids in 4,000 / 800 of 800 |
| `IgniteSemaphore(3)`, `IgniteLock`, `IgniteCountDownLatch` | 8 x 100 | max inside 1 of 3 allowed, plain counter 800 of 800, latch 0 |
| Continuous query | 4 writers x 2,000 updates, initial scan | 100 initial, 8,000 of 8,000 updates, 0 out of order per key |
| `destroyCache` during use | 6 threads, 5 rounds | 0 hangs, 0 unexpected exception types |
| Node stop under load | 8 threads, 1 round | close 210 ms, 0 hangs |
| Compute `call` x 400, `IgniteQueue` 4 producers 4 consumers | | 0 wrong, 2,000 of 2,000 taken, 0 duplicates |
| Interrupt before 24 public calls | 20 rounds each | cache, atomics, lock, semaphore, latch, compute, streamer: an exception with the flag kept (19 to 20 of 20); no silent loss |
| Interrupt a thread blocked in a lock wait | semaphore, `IgniteLock`, `IgniteQueue.take`, latch, 30 rounds each | no leaked permit, lock, element or count |

**Defect (known upstream, reproduced on 2.18.0): IGNITE-29241.** An interrupted ATOMIC `put` of a not yet registered `Externalizable` (or `writeObject`) value fails the wait for class registration, and `BPlusTree.invoke` reports that as `CorruptedTreeException: B+Tree is corrupted`, a CRITICAL_ERROR. With the default `StopNodeOrHaltFailureHandler` the JVM halts. Probe `ExternalizableTest`, agent off and default agent, same result: first put 1 failure handler call, an immediate repeat of the same put another call, a `Serializable` class with `writeObject` another; control (class registered first by an uninterrupted put, then the interrupted put) 0 calls and `ok`. Severity HIGH for a pool that is shut down with `shutdownNow()`. I did not patch Ignite; the control is the workaround in the JIRA issue. The probe replaces the failure handler with one that records, so the JVM is not halted.

**Observed, by design (LOW):** a thread blocked waiting for a key lock held by another transaction (pessimistic `put`/`get`, optimistic `commit`) ignores `interrupt()`: 9 of 9 rounds still parked in `GridFutureAdapter.get0` after 3 s, committed 5 to 21 ms after the holder released, flag still set. The lock futures call `ignoreInterrupts()` on purpose (`GridNearLockFuture:221`, `GridNearTxFinishFuture:126`); the only way out is a transaction timeout, default 0 (infinite). Not claimed as a defect.

Read, not run: `GridDhtColocatedLockFuture.cancel:594` and `GridTaskProcessor:1031` swallow interrupts on internal paths.

## Upstream search

Apache JIRA (read-only REST search): IGNITE-29241 "An interrupted ATOMIC put of a new Externalizable class is reported as a corrupted B+Tree and stops the node", status In Progress, created 2026-11-01, reproduced on 2.18.0 and master, draft PR apache/ignite#13779 with a reproducer, no fix pushed. Not searched further.

## async-test-lib

`AsyncIgniteTest`: 8 workers x 100 rounds on the two-node cluster, `detectAll = true`, atomic put/get, `IgniteAtomicLong`, a plain counter under `IgniteLock`, and one interrupted put of a new `Externalizable`.

| Agent | Plain counter / rounds | Node uptime | Reported |
|---|---|---|---|
| off | 800 of 800 | 21 s | nothing |
| default | 800 of 800 | 22 s | `AtomicityValidator` PROMPT on `GridCacheLockState` fields (Ignite internals) |
| `fields=true;collections=true` | test timed out at 120 s with 480 of 800 rounds | 139 s | `SemaphoreMisuseDetector` VERDICT (1,192 acquires, 0 releases on a `java.util.concurrent.Semaphore`, at the timeout), `LivelockDetector` PROMPT, `NonAtomicConcurrentMapUpdateDetector` PROMPT, `AtomicityValidator` PROMPT |

IGNITE-29241 was not reported in any configuration: the failure handler call is not an interrupt catch in a woven package, and the exception is caught inside Ignite. No detector idea fits without modelling Ignite's failure handler, so no detection issue drafted. The plain counter 478 versus atomic 480 in the full run is the timeout aborting two workers between the two statements, not a lost update.

Drafted: a bug for the 6x slowdown (21 s to 139 s, 800 rounds to 480 in 120 s) and a comment on #1841 for the VERDICT semaphore leak at a timeout (the other half of the full run's timeout). #1871 shape appeared (`AtomicityValidator` PROMPT on internal state): no draft.

## Running it

```bash
cd async-findings/probes/ignite2
export JAVA_HOME="C:/Program Files/Java/jdk-21.0.13.1"
mvn -B -q test -Dprobe.agent= -Dtest=ExternalizableTest   # agent off
mvn -B -q test -Dtest=DataTest+LifecycleTest              # default agent; add -Dprobe.opts=';fields=true;collections=true'
mvn -B -q test -Dprobe.agent= -Dtest=BlockedInterruptTest+TxWaitInterruptTest
```

## Not verified

- A patch to Ignite (the JIRA issue has one in progress), SQL, thin clients, persistence, baseline changes, partition loss, more than two nodes, JDK 25, Linux, async-test-lib main.
- The `fields=true;collections=true` slowdown was measured once per configuration, not split between weaving cost and the detectors.
