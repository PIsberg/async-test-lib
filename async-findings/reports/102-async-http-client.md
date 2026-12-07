# async-http-client 3.0.15: cancel() on a finished request calls onThrowable after onCompleted (MEDIUM)

Build: `org.asynchttpclient:async-http-client` 3.0.15 (latest on Maven Central), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores, loopback JDK `HttpServer`. Probe: [probes/ahc](../probes/ahc). Agent: `includes=com.example;org.asynchttpclient`, alone and with `fields=true;collections=true`.

Picked for severity: a common async HTTP client; the pooled-connection and cancel paths can mix up responses. Neither did here (below). The one defect found is a broken handler contract, rated MEDIUM: it is deterministic, not a race, and its cost depends on what the handler does in `onThrowable`.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | MEDIUM | `ListenableFuture.cancel()` on a request that has already completed calls `AsyncHandler.onThrowable(new CancellationException())` after `onCompleted`, and still returns true. A handler that counts failures, releases a resource or fails a downstream future in `onThrowable` does it for a request that succeeded. The usual `finally { future.cancel(true); }` triggers it. |

| `Twice`: 20,000 requests, response after 5 to 10 ms, cancel after N ms | 3.0.15 | Patched |
|---|---|---|
| cancel after 100 ms (response long done) | 19,339 told "completed" then CancellationException; 32 only the exception (a request slower than 100 ms) | 0 told both; 16 only the exception |
| cancel after 6 ms | 1,129 told both | 0 |
| cancel after 2 ms (during the response) | 0 | 2 told both (cancel and completion race; not fixed by the patch) |
| cancel after 0 ms | 0 | not run |

## Cause (read, then confirmed by patch)

`NettyResponseFuture.cancel` sets the cancelled flag, closes the channel and calls `onThrowable` without testing `isDone`; the `ON_THROWABLE_CALLED` guard only stops a second `onThrowable`. [patch/ahc.py](../probes/ahc/patch/ahc.py) returns false when `isDone` is set. The same method is unchanged on GitHub main (read, 2026-12-06).

## Upstream search

GitHub issue search in `AsyncHttpClient/async-http-client` for cancel after completion and `CancellationException` found no match. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [AsyncHttpClient/async-http-client#2428](https://github.com/AsyncHttpClient/async-http-client/issues/2428), see [the upstream reports list](../upstream-reports.md).

## What held

- No wrong body: 60,000 requests over keep-alive connections with 16 threads, a request timeout equal to the server delay, and 10% of them cancelled, each response matched its own path (`Mixup`, `LateCancel`).
- No hang: every future finished within 10 s; no `onCompleted` after a cancel that came first (0 of 2,000).
- A late `cancel()` did not close a connection another request was using: 20,000 requests with cancel in `finally` and 16 threads all completed, same as the control (`LateCancel`).
- With the 100 ms timer granularity of the default `HashedWheelTimer`, a 50 ms request timeout fired for 4 to 5% of requests with 40 to 60 ms server delays instead of about half. Not examined further.

## async-test-lib

`LateCancelTest`: 8 workers, 250 rounds, each waits for its response, then cancels in `finally`; `detectAll = true`; no assertion.

| Agent | Handlers told onCompleted then onThrowable | Reported | Detection issue |
|---|---|---|---|
| off | 2000 of 2000 | nothing | #1970 |
| default | 2000 of 2000 | atomicity prompt (not examined) | #1970 |
| `fields=true;collections=true` | 2000 of 2000 | shared collection prompt (not examined) | #1970 |

No new issue: this adds a second example to #1970 (a handler told two terminal outcomes). Main was not run.

## Running it

```bash
cd async-findings/probes/ahc
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dcancelafter=100 -cp "$CP" com.example.Twice
java -cp "$CP" com.example.Mixup
java -cp "$CP" com.example.LateCancel
mvn -B test -Dtest=LateCancelTest               # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux, other JDKs, HTTP/2, TLS, proxies, redirects, streaming bodies, WebSockets.
- The timer granularity observation, and whether the cancel/completion race (2 of 20,000 after the patch) is avoidable.
- async-test-lib main.

