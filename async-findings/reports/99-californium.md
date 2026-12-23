# Californium 3.14.0: a new observer can stay on the old value for good, and concurrent GETs of a large resource leave asynchronous callers with no callback at all (HIGH)

Build: `org.eclipse.californium:californium-core` 3.14.0 (latest final release on Maven Central; 4.0.0-M6 is a milestone and was not tested), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores, UDP on loopback, default CoAP settings. Probe: [probes/californium](../probes/californium). Agent: `includes=com.example;org.eclipse.californium`, alone and with `fields=true;collections=true`.

Picked for severity: a CoAP stack used for device state, where a stale reading or a request that never answers is the expensive failure.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | An observer that registers while the resource changes can be sent the old value under the new notification number. It discards the real notification as old and stays stale until the next change. |
| 2 | HIGH | A second GET of a block-wise resource to the same server through the same endpoint cancels the first. Abandoning one is deliberate; an asynchronous caller then gets neither `onLoad` nor `onError`. |
| 3 | LOW | A notification that arrives right behind the registration reply can be ignored and is only delivered by retransmission, seconds later. |

| Run (`Register`, one change per registration) | Never caught up (10 s) | Caught up late |
|---|---|---|
| 3.14.0, 3,000 trials | 4 | 19 |
| patched, 3,000 trials | 0 | 28 |
| 3.14.0, 1,000 trials | 2 | 5 |
| patched, 1,000 trials | 0 | 7 |
| `-Dafter=true`: change after the registration reply, 1,000 trials | 0 | 0 |

| Run (`Large`, `Async`, 4,000 byte resource) | Result |
|---|---|
| 4 threads, 4 `CoapClient`s, 50 synchronous GETs each | 1 complete, 199 returned `null` |
| 2 threads | 1 complete, 99 `null` |
| control: 1 thread | 50 of 50 complete |
| control: each client its own endpoint | 200 of 200 |
| control: each client its own resource | 200 of 200 |
| control: 100 byte resource (no block-wise transfer) | 200 of 200 |
| `Async`: 4 asynchronous GETs, 10 s later | `onLoad` 1, `onError` 0, neither 3 |
| `Async`, patched | `onLoad` 1, `onError` 3 |

## Cause

1. Read from the debug log of a stale trial, then confirmed by patch. `ObserveRelation.onResponse` adds the relation and then stamps the first reply with the resource's current notification number. If `changed()` raised it after the handler had read the value, the reply carries the old value under the new number, and `CoapClient` logs "dropping old notification" for the real one. The javadoc of `changed()` says "It's only ensured, that the last change will be transmitted."
2. `BlockwiseLayer.sendRequest` abandons the earlier transfer for the same URI, with a comment quoting RFC 7959 section 2.4 (one block-wise GET per resource per endpoint). Clients share one default endpoint, so unrelated callers collide. The earlier request is cancelled, and `CoapClient`'s message observer does not override `onCancel`, whose default does nothing. A synchronous `get()` returns `null`.
3. Read from the debug log, not patched. `UdpMatcher` matches the notification to the registration exchange while it is completing, then logs "ignoring response ... exchange not longer matching" and sends no acknowledgement.

[patch/coap.py](../probes/californium/patch/coap.py) is a candidate for 1 (stamp the first reply with the number the resource had before the handler ran, and notify again if it moved) and for 2 (report a cancelled request that is not an observe to `onError`). It confirms the causes; it is not a proposed upstream change. The jars are signed, so the patched classes have to go into a copy of the jar with the signature files removed.

## Upstream search

Searched eclipse-californium/californium issues for each; no report of these found (#596 is about a notification lost during a block-wise transfer). Nothing was filed upstream.

Reported upstream on 2026-12-07 as [eclipse-californium/californium#2428](https://github.com/eclipse-californium/californium/issues/2428), see [the upstream reports list](../upstream-reports.md).

Also reported upstream on 2026-12-07 as [eclipse-californium/californium#2429](https://github.com/eclipse-californium/californium/issues/2429) (finding 2), with an asserting `@AsyncTest` and a candidate diff, see [the upstream reports list](../upstream-reports.md).

## async-test-lib

All with `detectAll = true`; the tests assert nothing.

| Test | Agent off | Default | `fields=true;collections=true` | Main at c6ce35e1e | Detection issue |
|---|---|---|---|---|---|
| `RegisterTest` (1,000 invocations): stale observers | 13, nothing reported | 6, nothing reported | 0 reproduced; atomicity and executor prompts, latch and thread leak reports | 2, nothing reported (default) | [#1968](https://github.com/PIsberg/async-test-lib/issues/1968), late delivery [#1969](https://github.com/PIsberg/async-test-lib/issues/1969) |
| `LargeTest` (4 threads): `null` replies of 200 | 150, nothing reported | 150, atomicity prompt on cancellation flags | 150; prompts, thread leak `VERDICT` | 150, same (fields) | none: the test sees `null` |
| `AsyncGetTest`: handlers never called | 3, nothing reported | 3, nothing reported | 3; other reports only | 3, other reports only (fields) | [#1967](https://github.com/PIsberg/async-test-lib/issues/1967) |

Reports from those runs that are about the library under async-test-lib rather than the findings:

- `SharedByteBufferDetector`, `VERDICT`, on `BlockwiseStatus.buf`, which is used correctly. Reproduced without Californium (`BufferTwinCtorTest`, `BufferTwinTest`; `BufferTwinSyncTest` is silent), on 1.15.0 and main: [#1966](https://github.com/PIsberg/async-test-lib/issues/1966).
- `ThreadLeakDetector`, `VERDICT`, on daemon network threads started lazily: second repro on [#1963](https://github.com/PIsberg/async-test-lib/issues/1963).
- `LatchMisuseDetector`, `VERDICT`, on the probe's latch counted down once per notification: already fixed on main by #1767.

## Running it

```bash
cd async-findings/probes/californium
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dtrials=3000 -cp "$CP" com.example.Register
java -cp "$CP" com.example.Large
java -cp "$CP" com.example.Async
mvn -B test -Dtest=AsyncGetTest                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux, other JDKs, a real network, DTLS and TCP, Californium's own tests with the patch, the patches under `@AsyncTest`.
- 4.0.0-M6 and upstream main (the sources of the classes involved differ from 3.14.0; not run).
- Resources with their own executor, and NON observe requests.

