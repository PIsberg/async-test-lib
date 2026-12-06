# Armeria 1.43.1: no defect in the library; the agent breaks Armeria under collections=true

Build: `com.linecorp.armeria:armeria` 1.43.1 (latest on Maven Central, lastUpdated 2026-11-19), embedded server on localhost, async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores. Probe: [probes/armeria](../probes/armeria). Agent: `includes=com.example;com.linecorp.armeria`, alone, with `fields=true`, and with `fields=true;collections=true`.

Picked for severity: LINE's async HTTP and gRPC stack; one `WebClient` is shared by every caller, and a mixed-up reply, a retry that returns the wrong attempt, a circuit breaker that stays open, or a lost response at shutdown would reach every service built on it.

## Result

No defect found. Plain-Java scenarios (`Main`, `Main2`, `Main3`, `Main4`), 16 threads unless noted, no agent:

| Probe | Setup | Result |
|---|---|---|
| `echo` | 16 threads x 300, GET and POST of 0 to 999 bytes on one shared client | 4,800 of 4,800 replies carried their own id and checksum |
| `retry` | `RetryingClient`, every id answers 503 first, then 200 | 4,800 of 4,800 got the second attempt; the server saw exactly 2 attempts for every id |
| `cb` | `CircuitBreakerClient`, server always 500, 16 threads, 4 s, 300 ms open window | with `counterUpdateInterval` 1 ms: 36 server hits, 1 per open window afterwards; with the default 1 s interval: 382 hits before it opened (documented lag, not a defect) |
| `churn` | server `maxNumRequestsPerConnection=3`, client 2, idle timeouts 150 and 200 ms, H1C and H2C, 16 x 300 | 9,600 of 9,600 in 10 of 11 runs; once 3 of 4,800 H1C GETs failed with `IOException: connection aborted` and did not come back in 10 reruns; one run hit `BindException` from ephemeral port exhaustion on this machine (environment) |
| `stream` | streaming POST body written from a second thread, 16 x 200 | 3,200 of 3,200 bodies equal (length and hash) |
| `reconf` | `Server.reconfigure` in a loop for 5 s while 16 threads call a route present in every config | 39,028 reconfigurations, 21,922 requests, 0 wrong, 0 failed |
| `shutdown` | 64 slow requests in flight, `Server.stop()` with a 10 s drain | 64 of 64 completed with their own body |
| `limit` | `ConcurrencyLimitingClient` max 4, 16 x 300 | server saw at most 4 at once, 4,800 of 4,800 ok |
| `throttle` | `ThrottlingStrategy.rateLimiting(100)`, 5 s | 542 accepted (108 per second), 15,230 rejected |
| `lb` | round-robin and weighted (1:2:3), 3.2 million concurrent selects each | round-robin 1,066,667 / 1,066,667 / 1,066,666; weighted 533,367 / 1,066,667 / 1,599,966 (ideal 533,333 / 1,066,667 / 1,600,000) |
| `dyn` | `DynamicEndpointGroup` add and remove for 5 s against 16 selecting threads | 66,104,749 selects, 0 null, 0 stale, 0 errors |
| `dup` | `StreamMessage` duplicator, 6 children subscribing at random times, 16 x 300 rounds of 50 chunks | 4,800 of 4,800 rounds, every child saw all chunks in order |
| `abort` | writer thread and aborting thread race on one `HttpResponseWriter`, 16 x 2,000 | 32,000 of 32,000 completed, 0 hung, 0 double terminal signals |
| `rto` | per-attempt response timeout 100 ms, first attempt answers after 400 ms | 480 of 480 got the second attempt, never the late first |
| `timeout` | server request timeout 50 ms, services answering at 40 to 59 ms, 16 x 300 | 1,298 x 200 with the right body, 3,502 x 503, 0 hung, 0 mismatched |
| `close` | `ClientFactory.close`, `closeAsync`, `Server.stop` and `closeAsync` from 4 threads with 32 requests in flight, 40 rounds | 0 hung closes, 0 hung requests (252 completed, 1,028 failed fast, as expected) |
| `ctx` | after 4,800 requests, probe all worker loops and blocking executors for a leaked `RequestContext` | 832 probes, none leaked |

Read, not run: `DefaultEventLoopScheduler` has `private int cleanupCounter` incremented with a plain `++cleanupCounter` (line 239) and `OneEventLoopState.allActiveRequests` is written under the state's own lock (`AbstractEventLoopState.lock`) but read in `cleanup()` under the scheduler's `lock` (line 253), a different lock. The counter only paces a clean-up every 256 acquires; the read could see a stale zero for a state that has just been acquired and drop it from `states`, after which later requests build a fresh state for that endpoint. I did not provoke either; no visible failure, low severity. The check and the `remove` are separate steps even with correct locking.

## Upstream search

`gh search issues` and `gh search prs` on `line/armeria` for `OneEventLoopState allActiveRequests`, `DefaultEventLoopScheduler cleanup`, `EventLoopScheduler cleanupCounter`: no result. Not known upstream; I did not report it.

## async-test-lib

`ArmeriaTest`: 8 workers, 200 rounds, each worker calls a plain client and a client with `RetryingClient` and `CircuitBreakerClient` decorators on one embedded server; `detectAll = true`.

| Agent | Replies right | Reported |
|---|---|---|
| off | 1,600 of 1,600 | nothing |
| default | 1,600 of 1,600 | nothing; two stderr lines `Failed to instrument ...MapMakerInternalMap$WeakKeyStrongValueEntry (and $LinkedWeakKeyStrongValueEntry): MalformedParameterizedTypeException` |
| `fields=true` | 1,600 of 1,600 | `AtomicityValidator` PROMPT on `OneEventLoopState.allActiveRequests` and `DefaultEventLoopScheduler.cleanupCounter` (compound access and TOCTOU window, 8 threads), the two fields read above; same two stderr lines |
| `fields=true;collections=true`, `includes=com.example;com.linecorp.armeria` | test class fails to start | `VerifyError: Bad local variable type` in `MapMakerInternalMap.<init>`, thrown from `Server.builder()` |
| same, `includes` narrowed to Armeria's client, server and common packages | test class fails to start | the same `VerifyError`, now in `AbstractHttpHeadersBuilder.<init>` |
| `collections=true`, `includes=com.example` only | 1,600 of 1,600 | nothing (no Armeria class woven) |

The library found the two fields with `fields=true`; the default agent does not look at fields, as designed, so no gap issue.

Two agent bugs, drafted for filing:

- armeria-issue-1: `ConstructionWeaver` (`collections=true`) puts `ALOAD 0` before a constructor `RETURN` whose stack map frame has no locals. `java -javaagent:async-test-agent.jar=includes=com.linecorp.armeria.common.AbstractHttpHeadersBuilder;collections=true` is enough; `fields=true` on the same class is fine. A constructor compiled by javac 21 and 25 with a trailing `assert` did not reproduce it, so the repro needs Armeria's jar. No patched agent was built.
- armeria-issue-2: the default agent prints "Failed to instrument" for two shaded Guava classes.

## Running it

```bash
cd async-findings/probes/armeria
export JAVA_HOME=<JDK 21>                       # java on PATH may be newer
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"       # use : instead of ; outside Windows
java -Dthreads=16 -Dper=300 -cp "$CP" com.example.Main echo      # also retry, cb, churn, stream, reconf, shutdown
java -Dthreads=16 -cp "$CP" com.example.Main2 limit              # also throttle, lb, dyn
java -Dthreads=16 -cp "$CP" com.example.Main3 dup                # also abort, rto
java -Dthreads=16 -cp "$CP" com.example.Main4 timeout            # also close, ctx
mvn -B test -Dtest=ArmeriaTest                                   # add -Dprobe.agent= to run without the agent
```

## Not verified

- HTTPS and TLS, gRPC and Thrift, WebSocket, `HealthCheckedEndpointGroup`, DNS endpoint groups, `CachingService`, annotated services, Kotlin and Reactor adapters, Linux (epoll), JDK 25, async-test-lib main.
- The two low-severity reads above were not provoked; the H1C `connection aborted` once-in-11 failure was not explained (an idle-timeout race on the wire is the likely cause).
- The `VerifyError` root cause is read from `ConstructionWeaver.visitInsn` and the failing frame tables, not confirmed by a patched agent.
