# Helidon 27.0.2: Config.onChange loses listeners and throws ConcurrentModificationException (MEDIUM); a context supplier can deadlock its own registry; client whenComplete is never completed on failure

Build: `io.helidon.webserver:helidon-webserver`, `helidon-webclient`, `helidon-webserver-sse`, `helidon-webclient-sse`, `helidon-config`, `helidon-config-yaml` 27.0.2 (latest on Maven Central, lastUpdated 2026-11-17), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 27.0.1 (the 27.0.2 jars are class version 71, so JDK 21 cannot load them), Windows 11, 16 cores. Probe: [probes/helidon](../probes/helidon). Agent: `includes=com.example;io.helidon`, alone, with `fields=true`, with `collections=true`, and with `fields=true;collections=true`.

Picked for severity: Helidon SE is a server and client stack on virtual threads; a shared `WebClient` and its keep-alive pool serve every request thread, and `Config` reload feeds live settings. Wrong replies on a reused connection or silently lost reload callbacks would be high severity, so those paths were probed first.

## Result

Three defects, each reproduced agent-free and removed by a small patch (compiled against the 27.0.2 jars and put ahead of them on the classpath, `probes/helidon/src/patch/java`, `mvn -Ppatched`).

| # | Defect | Severity | Patch removes it | Known upstream |
|---|---|---|---|---|
| 1 | `ProviderImpl.listeners` is a plain `LinkedList`: `Config.onChange` called from several threads loses listeners, and a registration during a change delivery throws `ConcurrentModificationException` on the `config-changes` thread | MEDIUM | yes | not found |
| 2 | `ListContext.ClassifiedRegistry.get` runs the supplier under the registry read lock: a supplier that registers into its own context hangs forever, and a slow supplier blocks every `register` on that context | LOW to MEDIUM | yes | not found |
| 3 | `WebClientServiceRequest.whenComplete()` is never completed when the request fails before a response exists: read timeout, interrupt, connection refused | LOW | yes | not found |

1. Config listeners. 16 threads x 200 `cfg.get("pair").onChange(...)`, then one file change. Called, of 3,200 registered: 1 thread 3,200; 16 threads 550, 3,198, 306, 3,174, 2,366 (five runs); inside `@AsyncTest` (16 workers x 200 rounds) 31, 95, 19 and 1 of 3,200 in four runs. With a change file rewritten every 3 ms while one thread registers 400 listeners, 5 to 8 `ConcurrentModificationException` reached the `config-changes` threads' uncaught handler. Patched (`CopyOnWriteArrayList`): 3,200 of 3,200 in six runs, 0 exceptions. Cause: `ProviderImpl.onChange` does `listeners.add`, and `fireLastChangeEvent` iterates the list on a `newCachedThreadPool` thread, with no lock on either side.
2. Context supplier. `ctx.supply(Foo.class, () -> { ctx.register(new Bar("b")); return new Foo("f"); }); ctx.get(Foo.class)` never returns (thread WAITING on the write lock; 5 s bound). `ClassifiedRegistry.get` calls `item.get()` inside `lock.readLock()`, and `register` needs the write lock, which a read-lock holder can never get. A supplier that sleeps 1,000 ms made a concurrent `register` wait 1,001 ms. Patched (find the item under the lock, call `get()` after releasing): completes, and the same `register` waits 1 to 2 ms.
3. Client services. A `WebClientService` that opens a span and ends it from `request.whenComplete()`, 20 requests per case: normal, 404, POST, response closed unread, response half read: 20 of 20 ended. Read timeout: 0 of 20. Interrupt during the request: 10 of 20. Connection refused: 0 of 10. Patched (`ClientRequestBase.invokeServices` completes `whenSent` and `whenComplete` exceptionally when the chain throws): all ended, the failed cases with the exception. Helidon's own `WebClientTracing` ends its span after `proceed` and does not read `whenComplete`, so no first-party service is hit; a third-party one is.

What held (agent off, JDK 27):

| Probe | Setup | Result |
|---|---|---|
| `Plain.echo` | 16 threads x 400 GETs on ONE shared client, id in path | 6,400 of 6,400 replies carried their own id |
| `Plain.post` | 16 threads x 150 POSTs, 5 to 190 KB bodies | 2,400 of 2,400 echoed exactly |
| `Abuse.interrupted` | 8 threads x 60: interrupt a thread mid-request, then a fresh request on the same client | 480 of 480 right (431 requests aborted) |
| `Abuse.timeouts` | readTimeout 60 ms against a 300 ms route, then reuse | 320 of 320 right (320 timed out) |
| `Abuse.abandoned` | 1.2 MB response closed unread or after 1,000 bytes, then reuse | 480 of 480 right |
| `Shut` | server stopped with 24 and 16 clients mid-request; 30 start/stop cycles | stop 133 to 307 ms, no hang, 0 truncated bodies counted as success; no client hung |
| `Ctx.churn`, `Ctx.requestIsolation` | 16 threads register/get one type; 64 virtual threads x 2,000 request contexts | 0 nulls, 128,000 of 128,000 read back their own id |
| `Cfg.reload` | 8 readers on `Config.get("pair")` while the file is replaced 150 times, 4.9 million reads | 0 torn pairs |
| `Sse` | 16 threads x 60 SSE streams of 40 events on a shared client | 960 of 960 complete and in order |
| `Idle` | 6,000 clients, each pooling a connection, then `closeResource` | heap 6 to 7 MB flat |

Observed, not claimed: `onChange` deliveries can arrive out of order (the default executor is a cached pool): 0 to 9 backwards events in 100 changes; in 16 runs the listener still ended on the last value. Read, not run: `SimpleRetryPolicy.execute` and `ConfigUtils.shutdownExecutor` catch `InterruptedException` without restoring the flag (the first rethrows it as `ConfigException`).

## Upstream search

`gh search issues` and `gh search prs` on helidon-io/helidon for `ListContext`, `ProviderImpl`, config `onChange` threading and ordering, context supplier deadlock, `whenComplete`: nothing matching. Nearest: #11904 / #11907 (closed, `ListContext` unregister identity), a different bug in the same class. Nothing filed from here.

Checked again on 2026-12-07 and not reported: `ProviderImpl` on Helidon `main` (28.x) already adds listeners under a lock and fires on a copy, so defect 1 is fixed there but not in a 27.x release. `ConfigListenersProbeTest` fails on 27.0.2 (6,849 of 16,000 listeners never called) and passes with `-Ppatched`. See [the upstream reports list](../upstream-reports.md).

Reported upstream on 2026-12-07 as [helidon-io/helidon#13275](https://github.com/helidon-io/helidon/issues/13275) (defect 2), [#13276](https://github.com/helidon-io/helidon/issues/13276) (defect 3) and [#13277](https://github.com/helidon-io/helidon/issues/13277) (defect 1, for 27.x), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## async-test-lib

| Test | Agent off | default | `fields=true;collections=true` (and `collections=true` alone) |
|---|---|---|---|
| `ConfigAsyncTest` (defect 1; 16 workers x 200; listeners lost 3,169, 3,105, 3,181 of 3,200) | nothing | nothing | `SharedCollectionDetector` PROMPT: `java.util.LinkedList` write operations from 16 threads (writes: 3200) |
| `CtxAsyncTest.supplierRegisters` (defect 2) | nothing (`ThreadLeakDetector` on the helper threads of the test) | nothing | `LockUpgradeDeadlockDetector` FACT: read-write lock upgrade attempt on each of 6 threads |
| `HttpAsyncTest` (defect 3 shows as 181 to 185 uncompleted futures; 8 workers x 250 + 8 x 25 interrupted) | nothing; 16.5 s | nothing; 17.1 s | `CompletableFutureCompletionLeakDetector` VERDICT: 181 uncompleted futures, creation at `Http1ClientRequestImpl.invokeRequestWithEntity:322`; 37.2 s |

`fields=true` alone found none of the three; `collections=true` alone found all three. The right detectors fire, in collections mode only: draft [helidon-issue-1](../drafts/helidon-issue-1.md). The same run also gave `ExecutorShutdownDetector` PROMPT on 189 executors ("shutdown() never called, threads will leak"), which I believe are Helidon's per-connection virtual-thread executors (read, not shown by the report; the 6,000-client run above kept the heap flat): draft [helidon-issue-2](../drafts/helidon-issue-2.md). `AtomicityValidator` also prompted on `IdleInputStream.next` and `cancelled` (both volatile, handed over through the pool lock; not a defect that I could show). No agent InternalError, and no extra slowdown beyond `fields=true` taking 2.2x the time of the default agent on `HttpAsyncTest`. Main was not run.

## Running it

```bash
export JAVA_HOME="C:/Program Files/Java/jdk-27.0.1.1"          # Helidon 27 needs JDK 27
cd async-findings/probes/helidon
mvn -q -B test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/test-classes;target/classes;$(cat target/cp.txt)"    # use : instead of ; outside Windows
java -cp "$CP" com.example.Repro config      # listeners lost, ConcurrentModificationException
java -cp "$CP" com.example.Repro context     # supplier that registers into its own context
java -cp "$CP" com.example.Repro span        # whenComplete never completed
mvn -B test -Dtest=LstTest,CtxTest,SpanTest -Dprobe.agent=            # red
mvn -B test -Ppatched -Dtest=LstTest,CtxTest,SpanTest -Dprobe.agent=  # green: patched copies of ProviderImpl, ListContext, ClientRequestBase
mvn -B test -Dtest=ConfigAsyncTest,CtxAsyncTest,HttpAsyncTest         # agent runs; add "-Dprobe.extra=;fields=true;collections=true"
```

## Not verified

- A real application impact of defect 3 (a third-party client service), TLS, HTTP/2, WebSocket, the MP stack, Linux, JDK 25, async-test-lib main.
- Whether the out-of-order `onChange` delivery can leave a listener on a stale final value (not seen in 16 runs).
- The interrupt-flag catches in `SimpleRetryPolicy` and `ConfigUtils` (read only).
