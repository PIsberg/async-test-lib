# OpenFeign 13.19: two defects confirmed by patch (async retry sends a request after cancel; Http2Client builds one HttpClient per racing caller)

Build: `io.github.openfeign:feign-core`, `feign-java11`, `feign-okhttp` 13.19 (latest stable on Maven Central; 14.0-alpha1 is newer but a pre-release), against an embedded JDK `HttpServer`, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/feign](../probes/feign). Agent: `includes=com.example;feign`, alone and with `fields=true;collections=true`.

Picked for severity: the HTTP client layer of many Spring Cloud services; one proxy is shared by every request thread, and a retry loop that outlives a cancel repeats a non-idempotent call.

## Result

| Probe | Setup | Result |
|---|---|---|
| `Stress` | default client, java11 client, okhttp client; 16 threads x 200 calls on ONE shared proxy; GET, POST body, header per call, 503 retried twice by a RetryableException | 3,200 of 3,200 replies carried their own id, query, header and body, for each of the 3 clients |
| `Stress` | same with `BeanQueryMapEncoder` (plain `HashMap` metadata cache, shared) | 3,200 of 3,200 per client, no exception |
| `AsyncProbe correct` | `AsyncFeign` + `Http2Client`, 16 threads x 100, half of them retried | 1,600 of 1,600 |
| `AsyncProbe interrupt` | caller interrupted in the 2 s retry sleep, default and java11 client | `RetryableException` after 219 ms and 215 ms, interrupt flag kept: no defect (the old #624 shape is fixed) |
| `AsyncProbe cancel` | `future.cancel(true)` while the retryer sleeps 400 ms | **defect 1**: 3 of 3 runs, server hits 1 at cancel and 2 after; patched: 1 |
| `ClientDup` | one `Http2Client`, Options whose connect timeout differs from the wrapped client's, 16 threads first call at once, 10 rounds | **defect 2**: 16 `HttpClient` instances (selector threads) created in 9 of 10 rounds, expected 1 (round 7 read -101: earlier clients were collected between the two counts); patched: 1 in 10 of 10 |

## Defects

1. **Async retry sends one more request after the caller cancelled** (`feign.AsynchronousMethodHandler`, `executeAndDecode`). `shouldRetry` runs `retryer.continueOrPropagate`, which sleeps. A `cancel()` during that sleep completes the result future, but the lambda then calls `executeAndDecode(...)` again before `CancellableFuture.setInner` gets to cancel it, so the request is already on the wire. For a POST the ErrorDecoder chose to retry, the server sees a call the caller cancelled. Severity: medium-low (one extra attempt per cancel, only on a retryable failure). Confirmed by patch: re-checking `resultFuture.isDone()` after `shouldRetry` returns true and returning ([probes/feign/patch/feign/AsynchronousMethodHandler.java](../probes/feign/patch/feign/AsynchronousMethodHandler.java)) gives 1 hit in the same run.
2. **`Http2Client.getOrCreateClient` is get, then build, then put** on a `ConcurrentHashMap` of `SoftReference<HttpClient>`. Concurrent first calls with Options that differ from the wrapped client's each build a full `java.net.http.HttpClient` (selector thread, connection pool); one wins the map, the rest serve their one call and wait for GC. 16 clients for 16 callers, once per Http2Client and Options key. Severity: low-medium (a startup burst, not a steady leak). Confirmed by patch: building under `synchronized (clients)` gives 1 ([patch](../probes/feign/patch/feign/http2client/Http2Client.java)).

Read, not run: `Request.Options.setMethodOptions` (marked `@Experimental`) keeps one inner map per thread id in a `ConcurrentHashMap` that is never pruned, so a caller that sets it per virtual thread grows it without bound; options set on a caller thread are not seen by the async completion thread.

## Upstream search

`gh search issues --repo OpenFeign/feign` for cancel, CancellableFuture, async cancel, AsyncFeign retry, Http2Client, BeanQueryMapEncoder: nothing on either defect. Related and closed: #624 (Retryer retried without sleeping after an interrupt, fixed: `DefaultRetryer` restores the flag), #1523 (Http2Client thread leak). Not filed upstream.

Reported upstream on 2026-12-07 as [OpenFeign/feign#3762](https://github.com/OpenFeign/feign/issues/3762), see [the upstream reports list](../upstream-reports.md).

Also reported upstream on 2026-12-07 as [OpenFeign/feign#3763](https://github.com/OpenFeign/feign/issues/3763) (defect 2), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## async-test-lib

`FeignTest`: `sync` (plain, java11, bean encoder proxies) and `asyncCalls` (AsyncFeign), 8 workers, 100 rounds each, `detectAll = true`; 5,600 of 5,600 replies right in every configuration.

| Agent | Test run (mvn total) | Reported |
|---|---|---|
| off | 21.3 s | nothing |
| default | 17.4 s | nothing |
| `fields=true;collections=true` | 27.6 s | `NonAtomicConcurrentMapUpdateDetector` VERDICT on key -2147478648 (the clientKey of defect 2, 8 threads), `CompletableFutureBlockingCallbackDetector` FACT (`Thread.sleep` in the AsyncFeign retry callback on `ForkJoinPool.commonPool` workers), `SharedCollectionDetector` PROMPT on `HashMap` writes (not traced to a source) |

Defect 2 was found by the library under `collections=true` and not by the default agent; I took that as the documented opt-in and drafted nothing. Defect 1 (a retry that outlives a cancel) was not reported in any configuration: comment draft on #1971 (callback after cancel). A PROMPT-level shape of the per-call-object kind (#1871) did not appear.

## Running it

```bash
cd async-findings/probes/feign
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dthreads=16 -Dper=200 -cp "$CP" com.example.Stress
java -Dscenario=cancel -cp "$CP" com.example.AsyncProbe          # defect 1: hitsAfter2.5s=2
java -cp "$CP" com.example.ClientDup                             # defect 2: created=16
mvn -B test -Dtest=FeignTest                                      # add -Dprobe.agent= to run without the agent
```

Patched controls: compile the files under `patch/` into a directory (`javac -d target/patch -cp "$(cat target/cp.txt)" patch/feign/AsynchronousMethodHandler.java`) and put it before `target/classes` on the classpath.

## Not verified

- feign-hc5, feign-hystrix, Spring Cloud OpenFeign integration, `Capability` enrichment under load, `ResponseInterceptor` chains, `Logger` implementations, streaming (`StreamDecoder`) bodies, `ReadTimeoutInputStream` under a slow server (read only: no race found), `Options.setMethodOptions` growth (read only), Linux, async-test-lib main, 14.0-alpha1.
