# RSocket-Java 1.1.5: one half-open connection drop stalls a resumable session for 99 s with default settings, and then ends it (HIGH)

Build: `io.rsocket:rsocket-core` and `rsocket-transport-netty` 1.1.5 (latest on Maven Central and GitHub), reactor-core 3.4.41, reactor-netty 1.0.48, netty 4.1.117 as 1.1.5 resolves them, async-test-lib and async-test-agent 1.15.0, JDK 21.0.13, Windows 11. Probe: [probes/rsocket](../probes/rsocket). Agent: `includes=com.example;io.rsocket`, plus `fields=true;collections=true` where said.

Picked for severity: resumption promises that streams survive a lost connection without loss or repetition, and its failure cases are network timings that tests rarely produce.

## Result

**HIGH.** When the client loses a connection that the server has not noticed (a dropped NAT entry, a changed network), the client reconnects and sends RESUME within milliseconds, and the server does nothing with it until the old connection closes. If nothing else closes it, that is the keepalive timeout: 99 s with default settings. All traffic stops meanwhile. If the server produced more than its 100,000 byte frame cache in that time, or the resume session duration is shorter than the timeout, the session is then ended and every stream on it fails with `ClosedChannelException`.

`Stall`: one request stream, a forwarder that closes the client side and leaves the server side open. `Full` closes both sides.

| Keepalive, max lifetime, session duration | Stream, items per second | Drop | Outcome | With the patch |
|---|---|---|---|---|
| defaults (20 s, 90 s, 120 s) | about 490 | half-open | nothing for 99 s, then the stream fails and the client is disposed (2 runs) | data again after 560 ms |
| defaults | about 48 | half-open | data again after 99 s | not run |
| defaults | 5 | half-open | data again after 99 s | not run |
| defaults | about 490 | full | data again after 563 ms | not run |
| 1 s, 10 s, 120 s | about 490 | half-open | data again after 10.0 s | not run |
| 1 s, 30 s, 10 s | about 490 | half-open | nothing, client disposed at 10.0 s | data again after 560 ms |
| 1 s, 30 s, 10 s | about 490 | full | data again after 558 ms | not run |

`HalfOpen`: the same drop, three times in a row, with the old socket closed by hand 2 s later. While the server holds it, a request-response times out after 5 s and the stream is still; when it closes, the session resumes with nothing missing or repeated. Patched, requests are answered and the stream runs during all three drops.

## Cause

`ServerRSocketSession.resumeWith` puts the new connection in `connectionsQueue` and runs it only when no connection is active. The field comment says this is intended: "Such an approach ensure that the new connection will affect the resumption state anyhow until the previous (active) connection is finally closed". The old connection is closed by the server's own keepalive timeout. During the wait the server keeps accepting frames for the dead connection into `InMemoryResumableFramesStore`, which holds 100,000 bytes by default and evicts the oldest. From the debug log of a default run: RESUME received at 2.1 s, "Connection is lost" at 101.1 s, then "Mismatching remote and local state": server position 438,867, client has 4,282. By arithmetic, a server that sends more than about 1 kB/s on the session loses it under the defaults.

Confirmed by [patch/replace_active.py](../probes/rsocket/patch/replace_active.py): when a RESUME arrives and a connection is still active, `resumeWith` closes the active one. It is a candidate for confirming the cause and is not reviewed. With it, 100 two-sided cuts still delivered 8 of 8 streams exactly once and 8,000 of 8,000 responses and fire-and-forgets.

The RSocket protocol leaves detection of dead transports to the application ("TCP half-open connections ... are detectable by lack of KEEPALIVE frames"), and says a server MAY resume or reject. It does not require the server to wait.

## Upstream search

Searched the rsocket-java tracker for resume with half-open, keepalive timeout, network switch and a pending previous connection. No report of this was found. [#973](https://github.com/rsocket/rsocket-java/issues/973) (closed) is an earlier "Local and remote state disagreement"; [#1134](https://github.com/rsocket/rsocket-java/issues/1134) (open) is a different way a resumable session ends. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [rsocket/rsocket-java#1136](https://github.com/rsocket/rsocket-java/issues/1136), see [the upstream reports list](../upstream-reports.md).

## What held

With two-sided cuts, resumption was exact in every run:

- 8 request streams and 8 channels, 2,000 items each, up to 100 randomly spaced cuts: every item once, in order, with and without `cleanupStoreOnKeepAlive`.
- 16 threads sharing one client, 8,000 request-responses and 8,000 fire-and-forgets, up to 100 cuts: all answered, every fire-and-forget received once; no Netty leak report in a paranoid-level run with 30 cuts.
- 8 unthrottled streams of 50,000 items with `limitRate(16)` and 20 cuts: 400,000 of 400,000.

One limit seen: the same 8 streams with unbounded demand lost the session in 20 cuts (all 8 failed with `ClosedChannelException`, 1,166 of 400,000 items). The likely reason is more data in flight than the 100,000 byte cache holds; that was not confirmed.

## async-test-lib

| Test | Agent | Result | What the library reports |
|---|---|---|---|
| `HalfOpenTest`, `detectAll` | off, default, fields and collections | fails, 0 of 4 requests answered in 15 s | nothing |
| `ResumeUnderCutsTest` | off, default | passes, 1,600 of 1,600 | nothing |
| `ResumeUnderCutsTest`, also with `detectAll` | fields and collections | passes | the same `cacheSize` report, and with `detectAll` an `ArrayDeque` in `SharedCollectionDetector` |

The half-open cause is not named: [#1953](https://github.com/PIsberg/async-test-lib/issues/1953).

**False positive, filed as [#1952](https://github.com/PIsberg/async-test-lib/issues/1952).** `cacheSize` and the cached frames are only touched inside the store's work-in-progress drain loop. Two correct twins reproduce the reports: `WipStoreTest` (CAS loop on an `AtomicLongFieldUpdater`; `AtomicityValidator` and `SharedCollectionDetector`, 3 of 3 runs) and `WipCounterTest` (the textbook `getAndIncrement` and `decrementAndGet`; `AtomicityValidator`). A probe counter shows two threads were never inside either loop together. Both findings are `PROMPT` and fail no build.

## Running it

```
cd async-findings/probes/rsocket
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # ":" instead of ";" outside Windows
java -cp "$CP" com.example.Stall                          # default settings, takes about 100 s
java -Dfull=true -cp "$CP" com.example.Stall              # control: both sides cut
java -Ddrops=3 -cp "$CP" com.example.HalfOpen
java -Djitter=true -Dcuts=100 -Devery=60 -Dretry=1 -cp "$CP" com.example.Streams
java -Dcuts=100 -Devery=60 -Dretry=1 -cp "$CP" com.example.Mixed
mvn test                                                  # HalfOpenTest fails on 1.1.5
```

The `fields` runs pass `-Dprobe.agent=-javaagent:<agent jar>=includes=com.example;io.rsocket;fields=true;collections=true`. To apply the candidate fix, extract the `rsocket-core` 1.1.5 sources jar, run the patch script on that directory with `python -I`, compile `ServerRSocketSession.java` against `target/cp.txt`, and put the output first on the class path.

## Not verified

- A real network half-open: the forwarder imitates it on loopback.
- WebSocket transport, Spring's RSocket support, leases and fragmentation.
- Whether a server-side TCP error usually closes the old connection sooner in deployments. The keepalive timeout is the bound when nothing does.
- The security side of letting a RESUME close an active connection, which a real fix would have to weigh.
- The false positive against async-test-lib `main`.
