# tomcat-jdbc 11.0.29: the async-test agent breaks a correct pool (`isEmpty` hook calls `peek`)

**Verdict:** no tomcat-jdbc defect. **The agent changes what the library's code does: an async-test-lib defect, and the most serious one this hunt has found.** With `collections=true`, the agent rewrites every `Queue.isEmpty()` call into `AgentCollectionHooks.queueIsEmpty`. When the queue is not empty, that hook calls `receiver.peek()` itself. tomcat-jdbc's `FairBlockingQueue`, the pool's default idle queue, documents `peek()` as unsupported and throws `UnsupportedOperationException`. So `DataSource.getConnection()` fails under the agent and works without it. Two smaller findings: the interrupt detectors report a correctly handled interrupt in `FairBlockingQueue.poll` as swallowed (FACT tier, reproduced), and c3p0 has a real but narrow swallowed interrupt.

## How @AsyncTest was used

Probes in `probes/dbcp2/`, `probes/c3p0/` and `probes/tomcat-jdbc/` share one test shape: a pool of 4 over an in-memory H2 2.5.252 database, `@AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)`.

- Body: `ds.getConnection()`, then `SELECT SESSION_ID()` to identify the physical connection, recorded in a set of sessions in use. Seeing it already there counts as a double lease. The session is removed again before `close()`.
- `@AfterEach`: no borrow threw, no double lease, at most 4 leased at once, and at most 4 H2 sessions open at the end (counted from `INFORMATION_SCHEMA.SESSIONS`).
- Agent `fields=true;collections=true;includes=com.example;<pool package>`, async-test-lib built from main `1b9c0134f` (PR #1585 merge).

## Output

tomcat-jdbc with the agent:

```
TomcatJdbcPoolProbeTest.tearDown:60 borrows that threw ==> expected: <0> but was: <15>
PROBE-EXC java.lang.UnsupportedOperationException: E peek()
  at org.apache.tomcat.jdbc.pool.FairBlockingQueue.peek(FairBlockingQueue.java:514)
  at se.deversity.asynctest.AgentCollectionHooks.queueIsEmpty(AgentCollectionHooks.java:2259)
  at org.apache.tomcat.jdbc.pool.ConnectionPool.borrowConnection(ConnectionPool.java:1525)
  at org.apache.tomcat.jdbc.pool.ConnectionPool.getConnection(ConnectionPool.java:316)
  at org.apache.tomcat.jdbc.pool.DataSourceProxy.getConnection(DataSourceProxy.java:302)
```

The same test without the agent (`probes/tomcat-jdbc-noagent/`) passed 3 of 3 runs. The minimal test `FairQueueIsEmptyProbeTest` in the tomcat-jdbc probe uses `new FairBlockingQueue<>()` through `BlockingQueue`, and its body is only `offer(1); if (!isEmpty()) poll();`. It fails with the agent too:

```
Caused by: java.lang.UnsupportedOperationException: E peek()
	at se.deversity.asynctest.AgentCollectionHooks.queueIsEmpty(AgentCollectionHooks.java:2259)
```

## Analysis

`AgentCollectionHooks.queueIsEmpty` (main `1b9c0134f`, lines 2251-2262):

```java
boolean empty = receiver.isEmpty();
BlockingQueueDetector detector = queueDetector(receiver);
if (detector != null) {
    detector.agentHeadCheck(receiver, empty ? null : receiver.peek(), false);   // a call the user never made
}
return empty;
```

The hook adds a `peek()` to user code to learn which head the `isEmpty` answer was about. That is safe for the JDK queues and wrong in general:

- `FairBlockingQueue.peek()` (tomcat-jdbc 11.0.29 sources, line 514) is documented "@throws UnsupportedOperationException - this operation is not supported", and it throws.
- Any queue whose `peek` blocks, locks, costs real time or has a side effect behaves differently under the agent.
- The hook reaches the detector only when the queue is tracked. A plain `AbstractQueue` subclass used the same way did not trigger it (control `E19QueuePeekUnsupportedTest`, passed), so the break depends on which queues the detector follows. tomcat-jdbc's does get followed.

`AgentCollectionHooks` adds a `receiver.peek()` in two more places (lines 623 and 2301). They were not tested but carry the same risk.

**Impact:** a project that tests anything built on tomcat-jdbc's default fair pool, which ships inside Tomcat and Spring Boot's Tomcat pool option, with the agent's `collections=true` gets a `getConnection` failure that has nothing to do with its own code.

**Proposed fix (not implemented):** never let an observation call change user behaviour. Wrap the extra `peek()` in `try { ... } catch (RuntimeException e) { head = null; }` and treat the head as unknown, or call `peek()` only on receivers from `java.util` and `java.util.concurrent`. Pin it with `FairQueueIsEmptyProbeTest` (or an equivalent tracked queue whose `peek` throws) in the agent's test suite.

## Second finding: a handled interrupt reported as swallowed (FACT)

With the agent, InterruptMonitor and InterruptSwallowingDetector both reported:

```
InterruptedException caught at org.apache.tomcat.jdbc.pool.FairBlockingQueue.poll:157 is neither rethrown nor restored
```

The source (lines 155-183) stores the exception in the catch, `interruptedException = ix;`. After the cleanup it restores the flag when an item arrived, or does `throw interruptedException` when none did. That is correct, and the comment in the source explains it. The weaver looks only at the handler block, so a store-then-handle-later handler reads as a swallow.

Control `E20StoredInterruptTest` copies the shape: a catch that stores the exception, then `Thread.currentThread().interrupt()` or `throw interrupted` after it. It draws the same `InterruptMonitor` finding: "caught at com.example.E20StoredInterruptTest.awaitOrRestore:14 is neither rethrown nor restored". **False positive, FACT tier, reproduced.** Proposed fix: when a handler only stores the exception in a local, follow that local to a later `athrow` or `interrupt()` in the same method before reporting.

## The other pools

- **Commons DBCP2 2.14.0:** clean. Every invariant held: no double lease, at most 4 leased, at most 4 sessions. AtomicityValidator (PROMPT) on `DelegatingConnection.closed` and `defaultQueryTimeoutDuration` across 2-4 threads. That is consistent with a connection handed between borrowers through the pool's own synchronization, not investigated.
- **c3p0 0.15.1:** clean, every invariant held. InterruptMonitor and InterruptSwallowingDetector (FACT) on `C3P0ImplUtils.runWithContextClassLoaderAndPrivileges:424`. That catch only logs at SEVERE and does not restore the flag, around a `t.join()` on a helper thread. It is a real swallow, but only on the non-default `contextClassLoaderSource` values "library" and "none". Read from source, not reproduced. SharedCollectionDetector "HashSet written by 4 threads (2411 writes)" was not traced.

## Fix

- **tomcat-jdbc:** nothing needed.
- **c3p0 (minor):** restore the flag in that catch (`Thread.currentThread().interrupt()`).
- **async-test-lib:** the `queueIsEmpty` guard above (worth an issue at the top priority, since the agent makes a correct library fail), and the stored-exception handling in the interrupt weave.
