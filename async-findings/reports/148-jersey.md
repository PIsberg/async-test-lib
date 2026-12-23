# Eclipse Jersey 4.0.3: SseBroadcaster closes a healthy client on a burst of 300 events and discards what was buffered (confirmed by patch)

Build: `org.glassfish.jersey` `jersey-server`, `jersey-client`, `jersey-container-grizzly2-http`, `jersey-hk2`, `jersey-media-sse` 4.0.3 (latest stable on Maven Central; 5.0.0-M1 is a milestone and was not used), Grizzly server in process, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/jersey](../probes/jersey), patched control: [probes/jersey-fix](../probes/jersey-fix). Agent: `includes=com.example;org.glassfish.jersey`, alone and with `fields=true;collections=true`.

Picked for severity: a server-side JAX-RS runtime; a lost or mixed-up response, or a silently dropped push event, reaches every user of the service.

## Result

One defect (design-level, [P3]), one minor one ([P4]); the request, async and cold-start paths are clean.

| Probe | Setup | Result |
|---|---|---|
| `echo` | 16 threads x 200 GETs through ONE shared `Client` and `WebTarget` | 3,200 of 3,200 replies carried their own path |
| `cold` | 16 threads, each a new `Client`, first request right after server start (HK2 locator, resource model, first use) | 16 of 16 |
| `async` | 16 threads x 100 `@Suspended AsyncResponse`, 20 ms timeout handler, `resume()` scheduled at 15-25 ms | 1,597 resumed, 3 timed out, 0 where `resume()` returned true but the client saw the timeout or the reverse, 0 failed |
| `async` (test, agent off) | 8 workers x 150 rounds, same race, plus echo | 1,187 resumed, 13 timed out, 0 mismatches |
| `sse`, 1 client, 1 publisher, 100 and 200 events | one `SseBroadcaster`, one `SseEventSource` | 100 of 100, 200 of 200 |
| **`sse`, 1 client, 1 publisher, 300 events** | same | **0 of 300 received; the client reconnected (2 server sinks registered)** |
| **`sse`, 1 client, 1 publisher, 500, 1000, 2,000 events** | same | **0, 0, 1 received; reconnect each time** |
| `sse`, 4 clients, 4 publishers x 50 events | 200 events | 200 each (under the 256 limit) |
| **`sse`, 4 clients, 8 publishers x 500 events** | 4,000 events | **0 received by each of the 4 clients; 5 sinks registered (one reconnect)** |
| **`sse`, 16 clients, 4 publishers x 100 events** | 400 events | **1 received by each of the 16; 17 sinks registered** |
| `sse` patched control | `JerseySseBroadcaster` built on `PublisherStrategy.BLOCKING` (two constructor lines), classes ahead of the jar | 300 of 300, 2,000 of 2,000, 4 clients x 4,000 of 4,000, one connection each |

Cause, read in 4.0.3 and consistent with every row: `JerseySseBroadcaster` extends `JerseyPublisher` with the default `BEST_EFFORT` strategy, so `broadcast()` calls `SubmissionPublisher.offer` with `onDrop`. A subscriber is a `SubmissionPublisher` buffer of 256 items (`DEFAULT_BUFFER_CAPACITY`); when the publishing thread is more than 256 events ahead of the thread writing to the socket, `onDrop` calls `onError` on the `SseEventSinkWrapper` (which closes the sink) and cancels the subscription, which discards the buffered events. The client is healthy; it is simply behind a burst. `broadcast()` returns `CompletableFuture.completedFuture(lag)` either way, so the caller is never told, and `SseBroadcaster.onError` listeners are the only trace (none registered in the probe). The threshold is exact: 200 events pass, 300 do not.

Minor: `org.glassfish.jersey.internal.util.collection.Cache.apply` (line 89) catches `InterruptedException` from `Future.get()`, throws `new RuntimeException(ex)` and does not restore the interrupt flag. Reproduced agent-free (`CacheInterrupt`): a thread interrupted while waiting for another thread's computation of the same key gets the RuntimeException and `isInterrupted()` is false afterwards. Reachable from the server's per-parameter descriptor caches (`BeanParamValueParamProvider`, `DelegatedInjectionValueParamProvider`) on the first request that needs a key. Not confirmed by patch (the fix is one line, `Thread.currentThread().interrupt()`); I did not provoke it through a real request.

## Upstream search

Read-only, `gh search issues` and `gh issue view` on eclipse-ee4j/jersey. No issue describes this burst loss. Related: #4551 (open, 2020, "SSE: IllegalArgumentException: Unknown subscriber" while broadcasting at 30 Hz, same `onDrop` path, different symptom and no repro) and #5425 (closed, 2023, the MicroProfile REST client's `SseEventPublisher` was moved to the blocking strategy for the same backpressure reason, so the maintainers know the strategy matters; the server broadcaster still uses `BEST_EFFORT`). Nothing found for the `Cache.apply` interrupt. Open server-side concurrency issues seen and not probed: #6150 (`ChunkedOutput.flushQueue` run by two threads), #3519 (`ChunkedOutput` queue growth), #6068 (`ServerRuntime.AsyncResponder` races).

Reported upstream on 2026-12-07 as [eclipse-ee4j/jersey#6159](https://github.com/eclipse-ee4j/jersey/issues/6159), see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`SseBurstTest`: 4 workers x 1 round, each posts a request that broadcasts 100 events to one healthy client; `detectAll = true`. `AsyncRaceTest`: 8 workers, 150 rounds, shared `Client`, echo plus the async race; `detectAll = true`.

| Agent | Burst: events received of 400 | Async race | Reported |
|---|---|---|---|
| off | 1 | 1,187 ok, 13 timeouts, 0 wrong | nothing |
| default | 1 | 1,199 ok, 1 timeout, 0 wrong | `AtomicityValidator` PROMPT on the per-request client objects (`ClientRequest.method`, `OutboundMessageContext.entity`, `EntityInputStream.wrappedStream`, ...); the per-call-object shape of #1871; the dropped events and the closed sink are not mentioned |
| `fields=true;collections=true` | 1 | 1,197 ok, 3 timeouts, 0 wrong | `NonAtomicConcurrentMapUpdateDetector` PROMPT, HIGH: get-then-put on a `ConcurrentHashMap` keyed by `MessageBodyFactory$ModelLookupKey` by 8 and by 4 threads (a lookup cache filled with an equal value, so benign here: the key is computed twice); `SharedCollectionDetector` and `AtomicityValidator` PROMPT; nothing about the dropped events |

So the library did not detect the lost events under any of the three configurations. Draft: [drafts/jersey-issue-1.md](../drafts/jersey-issue-1.md) (a dropped-by-design bounded offer). The `Cache.apply` interrupt swallow was not reported either, but that probe was agent-free and I did not run it under the agent; no issue drafted.

## Running it

```bash
cd async-findings/probes/jersey
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dmode=sse -Dclients=1 -Dthreads=1 -Dper=300 -cp "$CP" com.example.Probe   # 0 of 300 received
java -Dmode=sse -Dclients=1 -Dthreads=1 -Dper=200 -cp "$CP" com.example.Probe   # 200 of 200
java -Dmode=async -Dthreads=16 -Dper=100 -cp "$CP" com.example.Probe
java -Dmode=echo -Dthreads=16 -Dper=200 -cp "$CP" com.example.Probe
java -Dmode=cold -Dthreads=16 -cp "$CP" com.example.Probe
java -cp "$CP" com.example.CacheInterrupt
# patched control: compile probes/jersey-fix/src with the classpath above into a directory and put it first on -cp
mvn -B test -Dtest=SseBurstTest                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- The `Cache.apply` interrupt through a real request, and by patch.
- Whether the maintainers treat the 256-event drop as intended. The JAX-RS `SseBroadcaster.broadcast` javadoc was not checked against it.
- The jdk-http and Servlet containers, the Apache and Jetty client connectors, `ChunkedOutput`, client `close()` with requests in flight, Jersey 5.0.0-M1, Linux, async-test-lib main.
