# HiveMQ MQTT Client 1.4.2: publishing stops for good after a reconnect with a smaller Receive Maximum, and one cut can leave a manual-ack subscriber in a reconnect loop (HIGH)

Build: `com.hivemq:hivemq-mqtt-client` 1.4.2 (latest release on Maven Central and GitHub), broker `com.hivemq:hivemq-community-edition-embedded` 2026.5 (latest on Maven Central), async-test-lib and async-test-agent 1.15.0, JDK 21.0.13, Windows 11. Probe: [probes/hivemq-client](../probes/hivemq-client). Agent: `includes=com.example;com.hivemq.client`, plus `fields=true;collections=true` where said.

Picked for severity: an MQTT client is a delivery path, and its reconnect handling is the part that tests rarely reach.

## Result

| # | Severity | Finding |
|---|---|---|
| 1 | HIGH | After a reconnect to a broker that announces a smaller Receive Maximum, the client sends at most one window of QoS 1 publishes and then nothing. State stays `CONNECTED`; the publish futures never complete. |
| 2 | HIGH | After one connection cut, a QoS 1 subscriber with a set Receive Maximum and unacknowledged messages can disconnect itself about once a second for as long as it stays behind. With manual acknowledgement and 1 s per message it made no progress in 230 s. |

### 1. Publishing stops

`Failover`: one address, two embedded brokers behind a forwarder. The client publishes, the connection is cut, and it reconnects to the second broker. Each batch waits 15 s.

| Receive Maximum, first then second broker | Batch size | Before | After, batches 1 to 3 | With the patch |
|---|---|---|---|---|
| 20 then 5 | 100 | 100 | 5, 0, 0 | 100, 100, 100 |
| 100 then 50 | 500 | 500 | 50, 0, 0 | 500, 500, 500 |
| 20 then 20 (control) | 100 | 100 | 100, 100, 100 | not run |

`ShrinkingWindow`: a stub broker that sets the window exactly, session resumed unless said. "Sent" were unacknowledged at the cut, "queued" were published while away, "later" after the reconnect. Counts are publish futures completed after 30 s (first two rows) or 15 s.

| First, second | Sent | Queued | Later | Patched |
|---|---|---|---|---|
| 10, 3 | 5 of 5 | 1 of 5 | 0 of 5 | all |
| 10, 10 | 5 of 5 | 5 of 5 | 5 of 5 | not run |
| 10, 3 | 5 of 5 | none | 3 of 40 | not run |
| 10, 3 | none | none | 3 of 40 | 40 of 40 |
| 20, 10 | none | none | 10 of 100 | not run |
| 3, 3 | 3 of 3 | none | 20 of 20 | not run |
| 3, 10 | 3 of 3 | none | 20 of 20 | not run |
| 10, 3, session gone | none | 8 of 8 failed with an error | 3 of 5 | not run |

The simplest case needs nothing in flight: an idle publisher whose broker comes back with a smaller window. One further reconnect released the backlog in the 40-later case (45 of 45) and only part of it in the first row (9 of 15).

### 2. Redelivery loop

`SlowConsumer`: persistent session, Receive Maximum 10, one worker thread, a backlog on the broker, one connection cut while it works.

| Acknowledgement, time per message | Backlog | Cut | Outcome |
|---|---|---|---|
| manual, 1 s | 40 | once | after 230 s: 12 of 40 distinct messages, one of them handled 208 times, 227 disconnects |
| manual, 1 s | 40 | never | 40 of 40, once each, 0 disconnects |
| manual, 1 s, patched | 40 | once | 40 of 40 by 40 s, at most twice, 1 disconnect |
| manual, 300 ms | 200 | once | after 70 s: 12 of 200 distinct, 69 disconnects |
| manual, 100 ms | 600 | once | 600 of 600 by 70 s, 2 disconnects |
| automatic, 200 ms | 600 | once | 600 of 600, 1 disconnect |
| manual, 1 s, Receive Maximum 65535 | 100 | once | 1 disconnect, messages handled up to twice, progress continues |

`Redelivery`: no backlog; the subscriber holds N unacknowledged messages, the connection is cut once, and the application stays busy.

| Case (Receive Maximum 10) | Disconnects while busy | Patched |
|---|---|---|
| manual, 10 held, 30 s | 31 | 1 |
| manual, 6 held, 30 s | 30 | 1 |
| manual, 5 held, 30 s | 1 | 1 |
| manual, 10 held, 120 s | 118 | not run |
| manual, 10 held, QoS 2 | 1 | not run |
| automatic, callback stuck, 300 messages, 30 s | 29 and 31 in two runs | 1 |

In `Redelivery` the loop ended once the application acknowledged at once: 20 of 20 new messages arrived. In `SlowConsumer` the application never gets that far ahead, because each acknowledgement takes longer than the connection that would carry it.

## Cause

**1.** `MqttOutgoingQosHandler.onSessionStartOrResume` takes the new window as `sendMaximum` and, when it is smaller, only withholds future requests (`shrinkRequests`). Demand already granted upstream is not taken back, so more publishes can be queued than the window holds. `run()` then writes one window and schedules itself again only if it dequeued something; with the window full the next pass writes nothing and gives up. `onNext` schedules a pass only when the queue counter was zero, and `completePending` only when `resendPending != null`. With a counter above zero and no resends left, nothing runs the handler again. Confirmed by [patch/window.py](../probes/hivemq-client/patch/window.py): one condition, `completePending` also reschedules while the counter is above zero.

**2.** `MqttIncomingQosHandler` treats a QoS 1 publish redelivered on a new connection as a new message and queues it beside the copy that is still waiting. `MqttIncomingPublishService.onPublishQos1Or2` refuses a publish when `qos1Or2Queue.size() >= receiveMaximum`, and the client disconnects with "Received more QoS 1 and/or 2 PUBLISH messages than allowed by receive maximum". The broker is within its limit: the extra entries are copies from the dead connection. An acknowledgement for such a copy is not written, because its connection index is old. So the loop starts when the stale entries plus what the broker sends on the new connection exceed the Receive Maximum: with a backlog on the broker one stale entry is enough, without one it takes more than half the window. Confirmed by [patch/redelivery.py](../probes/hivemq-client/patch/redelivery.py), which keeps the queued copy when a DUP publish arrives for it. Both patches are candidates for confirming the cause; neither is reviewed.

The two files are identical on `master` (3cce4ebde, 2026-12-03).

## Upstream search

Searched the hivemq-mqtt-client tracker for receive maximum, reconnect, redelivery and the disconnect reason text. No report of either mechanism was found. [#554](https://github.com/hivemq/hivemq-mqtt-client/issues/554) and [#620](https://github.com/hivemq/hivemq-mqtt-client/issues/620) (closed) describe `send()` blocking; whether either is finding 1 is not known. [#481](https://github.com/hivemq/hivemq-mqtt-client/issues/481) (closed) is about never acknowledging a message. Nothing was filed upstream.

Reported upstream on 2026-12-07 as [hivemq/hivemq-mqtt-client#887](https://github.com/hivemq/hivemq-mqtt-client/issues/887), see [the upstream reports list](../upstream-reports.md).

## What held

`SharedClientTest`: 8 threads and 100 rounds publishing QoS 1 and 2 through one client, a second client receiving, with 160 subscribe and unsubscribe pairs meanwhile. 800 of 800 arrived, none twice, with the agent off, with default options, with `fields=true;collections=true`, and under `detectAll`. QoS 2 did not loop in `Redelivery`.

## async-test-lib

| Test | Agent | Fails | What the library reports |
|---|---|---|---|
| `FailoverTest`, `detectAll`, `get(10 s)` | off, default | yes, by the timeout; 5 of 40 publishes complete | nothing |
| `FailoverTest`, `detectAll`, `get(10 s)` | fields and collections | yes, by the timeout | a swallowed interrupt in `MqttPublishFlowables.add` (unrelated) |
| `FailoverTest`, `detectAll`, `join()`, 20 s round timeout | fields and collections | yes, round timeout | thread dump, `LivelockDetector` starved threads (PROMPT), the same interrupt report |
| `RedeliveryTest`, `detectAll` | off, default, fields and collections | yes, by its own assertion (15 or 16 disconnects in 15 s) | nothing, except the interrupt report with fields and collections |

Neither cause is named. Detection issues: [#1950](https://github.com/PIsberg/async-test-lib/issues/1950) for the abandoned drain loop, [#1951](https://github.com/PIsberg/async-test-lib/issues/1951) for the redelivery loop.

The interrupt report is correct by reading: `add` catches `InterruptedException`, logs and returns without restoring the flag and without handing the publish on. A run meant to reach that branch (`send()` blocked, then interrupted, while reconnecting) did not block in 91,000 calls over 3 s (that probe is not kept), so the effect on the publish future was not reproduced.

## Running it

```
cd async-findings/probes/hivemq-client
mvn -q compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
CP="target/classes;$(cat target/cp.txt)"      # ":" instead of ";" outside Windows
java -cp "$CP" com.example.Failover                       # finding 1, real brokers
java -Dsent=0 -Dqueued=0 -Dlater=40 -cp "$CP" com.example.ShrinkingWindow
java -cp "$CP" com.example.SlowConsumer                   # finding 2
java -Dmanual=false -Dheld=300 -cp "$CP" com.example.Redelivery
mvn test                                                  # FailoverTest and RedeliveryTest fail on 1.4.2
```

To apply a candidate fix, extract the 1.4.2 sources jar, run the patch script on that directory with `python -I`, compile the changed file against `target/cp.txt`, and put the output first on the class path.

## Not verified

- Brokers other than HiveMQ Community Edition 2026.5 and the stub. Finding 1 needs a broker whose Receive Maximum is lower after the reconnect than before it (a restart with new settings, a failover to a differently configured node). How often that happens in deployments was not measured.
- Finding 2 needs a Receive Maximum that the broker fills. With the client default of 65535 and this broker it did not loop.
- With this broker, messages published to a connected subscriber that acknowledged nothing arrived one at a time, so `Redelivery` publishes while the subscriber is away. A stub that sent 10 at once had all 10 delivered by the client.
- MQTT 3.1.1 clients, TLS, WebSocket transport, and client versions before 1.4.2.
- QoS 2 publishing across a window change.
