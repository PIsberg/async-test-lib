# SNMP4J 3.13.2: a table read fails with "Request timed out" although the agent answered every request (HIGH)

Build: `org.snmp4j:snmp4j` 3.13.2 (latest on Maven Central), async-test-lib and async-test-agent 1.15.0 from Maven Central, JDK 21.0.13, Windows 11, 16 cores, SNMP over UDP on loopback. Probe: [probes/snmp4j](../probes/snmp4j). Agent: `includes=com.example;org.snmp4j`, alone and with `fields=true;collections=true`.

Picked for severity: the common Java SNMP stack in network monitoring, where a false timeout is a false alarm and a doubled row is wrong data.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | A retry timer that fires after a response has arrived, but before the listener has cancelled the request, calls the listener with a timeout. Retries left do not matter. `TableUtils` then ends the table with "Request timed out"; `SnmpCompletableFuture` can fail although it holds the response. |
| 2 | MEDIUM | `cancel()` can return while a retry registered during the cancellation stays armed. The listener is called again afterwards. With finding 1 fixed, this delivered table rows twice with no error. |

The agent in the probe answers every request. "Near the timer" means after 95 to 105 ms (table reads) or 99 to 102 ms against a 100 ms timeout.

| `Table`: 8 threads, 200 rows, `GETBULK`, 5 retries | 3.13.2 | Both patches |
|---|---|---|
| near the timer, 400 reads | 14 "Request timed out" (11 partial tables) | 400 complete |
| near the timer, 200 reads (earlier run) | 6 timed out | 200 complete |
| 5 to 150 ms, 400 reads | 1 timed out | 400 complete |
| control: 20 to 30 ms, 200 reads | 200 complete | not run |

| `Table`, near the timer, one patch only, 400 reads | Result |
|---|---|
| timer patch only | 398 complete, 2 with duplicate rows and no error |
| cancel patch only | 391 complete, 9 timed out |

| `Cancel`: 20,000 requests, listener cancels in its first callback | Told both response and timeout | Called after `cancel()` returned (response / timeout) |
|---|---|---|
| no retries, 99 to 101 ms, 3.13.2 (two runs) | 13, 16 | 3 / 3, 2 / 2 |
| 2 retries, 99 to 102 ms, 3.13.2 (three runs) | 30, 25, 33 | 8 / 18, 10 / 13, 10 / 18 |
| both patches (two runs with 2 retries, one with none) | 0 | 0 / 0 |
| timer patch only, 2 retries | 0 | 19 / 0 |
| cancel patch only, 2 retries | 15 | 0 / 4 |
| control: no retries, 20 to 30 ms | 0 | 0 / 0 |

| `Futures`: 20,000 `SnmpCompletableFuture`s, 99 to 101 ms | Failed with a timeout but holding a response | Completed but holding a timeout event |
|---|---|---|
| 3.13.2 (two runs) | 12, 13 | 5, 5 |
| both patches | 0 | 0 |

## Cause (read, then confirmed by patch)

1. `Snmp.PendingRequest.run` sets `pendingRetry` false when `responseReceived` is true, and then takes the `else if (!finished)` branch, which is the timeout callback. `finished` is only set once the listener cancels.
2. A retry is a plain `PendingRequest` under the same handle. `cancel()` removes one entry from `pendingRequests`; if the timer thread is sending a retry at that moment, the new entry is registered while `cancel()` waits for the old one's monitor, and stays.

[patch/snmp.py](../probes/snmp4j/patch/snmp.py) holds both candidate fixes (`timer` or `cancel` as a second argument applies one).

## Upstream search

Two web searches, which reach the snmp4j mailing list archive, found no matching report. The project's issue tracker was not searched. Nothing was filed upstream.

## What held

A fresh SNMPv3 manager (`HMAC192SHA256`, `AES128`) used by 32 threads at once, so that engine discovery overlapped with requests, answered 3,200 of 3,200 requests, as did runs with 1 and 4 threads and the warmed-up control (`V3`).

## async-test-lib

All with `detectAll = true`; the tests assert nothing.

| Test | Agent off | Default | `fields=true;collections=true` | Detection issue |
|---|---|---|---|---|
| `TableTest` (400 reads): ended in an error | 26; virtual thread pinning only | 13; pinning, atomicity prompts on PDU and target fields | 13; pinning, spurious wakeup | [#1970](https://github.com/PIsberg/async-test-lib/issues/1970) |
| `CancelTest`: told both outcomes | 53, nothing reported | 104, nothing reported | 292; atomicity prompts (some on `PendingRequest` fields), shared collection prompt | [#1970](https://github.com/PIsberg/async-test-lib/issues/1970) |
| `CancelTest`: calls after `cancel()` (response / timeout) | 3 / 40 | 67 / 92 | 185 / 223 | [#1971](https://github.com/PIsberg/async-test-lib/issues/1971) |

The pinning reports are true: `AsyncTest` workers are virtual threads here and synchronous sends wait inside `synchronized`. The spurious wakeup report is true too: `TableUtils.getTable` waits once, outside a loop; a correct timed wait loop shaped like `Snmp.send` stays silent (`WaitLoopTest`). In the `fields` run of `CancelTest` 348 requests were still pending and 281 listeners had not completed a first callback when counted; this was not examined.

## Running it

```bash
cd async-findings/probes/snmp4j
mvn -q -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # use : instead of ; outside Windows
java -Dtables=400 -cp "$CP" com.example.Table
java -Dretries=2 -Dfrom=99 -Dto=102 -Drequests=20000 -cp "$CP" com.example.Cancel
java -cp "$CP" com.example.Futures
java -cp "$CP" com.example.V3
mvn -B test -Dtest=CancelTest                 # add -Dprobe.agent= to run without the agent
```

## Not verified

- Linux, other JDKs, a real network, SNMP4J's own tests with the patches, the patches under `@AsyncTest`.
- How often a reply lands this close to the timer in real deployments. The counts above come from an agent tuned to do it.
- TCP, TLS and DTLS transports, multicast requests, `TreeUtils`.
- async-test-lib main.

