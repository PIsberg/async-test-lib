# Apache Thrift 0.25.0: two stop() defects confirmed by patch, one interrupt leak

Build: `org.apache.thrift:libthrift` 0.25.0 (latest on Maven Central, lastUpdated 2026-10-01), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/thrift](../probes/thrift). Agent: `includes=com.example;org.apache.thrift`, alone and with `fields=true;collections=true`. No Thrift compiler here, so the calculator service (`add(i32, i32)`) is hand-written against the protocol classes (`Calc.java`), including a `TAsyncClient` and `TAsyncMethodCall` in the shape generated code has.

Picked for severity: the RPC stack under Hive, HBase, Cassandra clients and many internal services; a server that cannot be stopped, or a client call that never answers, hangs a deployment or a test suite.

## Result

| Probe | Setup | Result |
|---|---|---|
| `TThreadPoolServer`, `stop()` right after `serve()` was started (`Repro stoplost pool`) | 10 rounds | **10 of 10: `serve()` still running 2 s later; the thread spins in `accept()`, 880,621 WARN lines in about 20 s** |
| same, patched control (`FixedPoolServer`) | 20 rounds | 0 of 20 stuck |
| same on `TThreadedSelectorServer`, `TNonblockingServer`, `THsHaServer` | 40, 20, 20 rounds | 0 stuck |
| `TAsyncClientManager.stop()` with a call in flight (`Repro asyncstop`) | 1 call, handler 1.5 s | **callback never fired in 6 s (neither `onComplete` nor `onError`)** |
| `call()` racing `stop()` (`Repro asyncstoprace`) | 200 rounds | **199 accepted by `call()`, 0 of 199 got a callback within 1 s**, 1 rejected |
| same, patched manager (`target/patched`) | 200 rounds | 198 accepted, 198 completed (error callback), 2 rejected, 0 lost |
| Interrupt the thread running `serve()` (`Repro interruptserve`) | 1 connection | `TThreadedSelectorServer`: `serve()` returns, accept and 2 selector threads stay alive; `THsHaServer` and `TNonblockingServer`: 1 selector thread stays alive and `TNonblockingServer` keeps answering the open connection (`isServing` is false). Patched control (`FixedSelectorServer`): 0 threads left |
| `stop()` during 8 looping clients (`Repro serverstop`) | 4 server types | `serve()` returns in 3 to 8 ms; 8 of 8 clients end with an error, 0 blocked, 0 wrong sums (65,633, 10,261, 1,168, 6,773 correct calls) |
| `ServerLoadTest` | 4 server types x 8 threads x 100 connections x 20 calls | every reply carried its own sum, 3 of 3 configurations |
| `AsyncClientTest` | one shared `TAsyncClientManager`, 8 threads x 200 calls | 1,600 of 1,600 correct, 3 of 3 configurations |

Defects:

1. **[P3] `TThreadPoolServer.preServe()` runs `stopped_ = false` after a `stop()` that already happened.** `stop()` also closes the server socket, so `execute()` then loops on `accept()` throwing `No underlying server socket.` and logging a WARN each time, forever: 100% of one core, `serve()` never returns, `stop()` cannot be repeated to any effect. It needs a `stop()` that arrives before the serve thread reached `preServe` (any shutdown during startup, or `stop()` before `serve()`). Fix (a subclass is enough to show it): remember the request in a volatile and set `stopped_ = true` again after `super.preServe()`. Patched: 0 of 20. The master source fetched on 2026-12-06 still has `stopped_ = false` in `preServe`. Waiting for `isServing()` first avoids it.
2. **[P3] `TAsyncClientManager.stop()` drops every pending and in-flight call without a callback.** The select loop ends on `running = false`, closes the selector, and never calls `onError` on `pendingCalls`, on `timeoutWatchSet`, or on registered keys. `call()` also checks `isRunning()` and then enqueues, so a call that races the exit is accepted and lost (199 of 199). Anything waiting on that callback (a latch, a `CompletableFuture` adapter) hangs for good. Patched manager (fail outstanding calls after `closed = true`, and `call()` removes its own entry when `closed`): 0 lost in 200 rounds. Master still has the same loop exit.
3. **[P4] An interrupt of the thread in `serve()` leaves the IO threads running.** `TThreadedSelectorServer.waitForShutdown` and `THsHaServer` log and carry on to `gracefullyShutdownInvokerPool`; `TNonblockingServer.joinSelector` restores the flag and returns. In all three `serve()` returns and `isServing()` is false while selector threads live until a later `stop()`. Patch (stop and join again on interrupt): 0 threads left. Arguably a documented limit of an interrupted wait; reported for completeness.

## Upstream search

apache JIRA THRIFT text queries (`TThreadPoolServer` + `stop`, `stopped_`, `preServe`, `TAsyncClientManager` + `stop`, `pending`, `hang`, `No underlying server socket`): no issue for 1 or 2. Related, not the same: THRIFT-4252 and THRIFT-2441 (shutdown with clients connected, fixed), THRIFT-4858 (confusing message on closed socket), THRIFT-6581 (nonblocking servers leave connections open when a select thread ends with an error), THRIFT-2108 and THRIFT-836 (async manager timeout race and CancelledKeyException, fixed). GitHub issues are off for apache/thrift. A text search is not proof that nothing is filed.

## async-test-lib

`DefectsTest` asserts the correct behaviour of defects 1 and 2 as @AsyncTest (`detectAll = true`), so it fails by design on 0.25.0 (2 of 2 tests fail in every configuration; the leaked serve threads keep spinning until the fork exits).

| Agent | Reported |
|---|---|
| off | LatchMisuseDetector, CountDownLatchDetector (VERDICT: the test's latch awaited 1 time, 0 countDown calls) and ThreadLeakDetector (VERDICT, HIGH: `serve` thread started and still alive, stack in `TServerSocket.accept`) |
| default | **only** AtomicityValidator PROMPT; none of the three above, in 3 of 3 runs |
| `fields=true;collections=true` | the same three VERDICT findings as agent off, plus AtomicityValidator PROMPT |

So the library named the symptoms (a hung wait, a leaked thread) with the agent off and with fields and collections, never the cause, and under the default agent it named nothing for a run that fails two assertions. `ServerLoadTest` and `AsyncClientTest` (correct code paths): default agent AtomicityValidator PROMPT on `TNonblockingSocket.timeout` (8 threads, each its own socket) and `TConfiguration.maxFrameSize` (a per-transport object), the per-call-object shape of #1871; the other configurations reported nothing. Test time: ServerLoadTest 13.1 s off, 11.8 s default, 34.0 s fields and collections.

## Running it

```bash
cd async-findings/probes/thrift
export JAVA_HOME="/c/Program Files/Java/jdk-21.0.13.1"
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Drounds=10 -cp "$CP" com.example.Repro stoplost pool         # defect 1 (pool-fixed: patched)
java -cp "$CP" com.example.Repro asyncstop                          # defect 2 (also asyncstoprace)
java -cp "$CP" com.example.Repro interruptserve selector            # defect 3 (selector-fixed: patched)
java -cp "$CP" com.example.Repro serverstop hsha                    # clean
# patched TAsyncClientManager: compile src/patched/java/... into target/patched and put it first on -cp
mvn -B test -Dtest=DefectsTest        # fails by design; add -Dprobe.agent= for agent off
mvn -B test -Dtest=ServerLoadTest "-Dprobe.extra=;fields=true;collections=true"
```

## Not verified

- `TSaslServerTransport.Factory.getTransport` keeps the new transport only in a `WeakReference` between creation and `return ret.get()`: a GC in that gap could return null. Read only, not provoked (needs a SASL PLAIN server).
- `TFramedTransport(transport, maxLength)` mutates the `TConfiguration` of the transport underneath, so a configuration shared between connections takes the last `maxLength`. Read only.
- TSocket timeouts, `TServerSocket.close` against `accept` beyond defect 1, TSaslTransport interrupts, shared `TTransport` or `TProtocol` misuse (documented not thread-safe), Linux, async-test-lib main.
