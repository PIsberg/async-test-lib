# Eclipse Milo 1.1.8: after a short reconnect the next notification of a quiet subscription takes about 20 s (high)

Build: `org.eclipse.milo:milo-sdk-server` and `milo-sdk-client` 1.1.8 (latest final release on Maven Central; 1.2.0-RC4 is the newest build), `async-test-lib` and `async-test-agent` 1.15.0 (Maven Central), JDK 21.0.13.1, Windows 11. Probe: [../probes/milo](../probes/milo). Agent: default options with `includes=com.example;org.eclipse.milo`, and a separate run with `fields=true;collections=true`.

Picked for severity: Milo is an OPC UA server and client. Applications use it to carry alarms, events and value changes out of industrial control systems.

## Result

Server and client run in one JVM over loopback, security None. The client connects through a small TCP forwarder (`Proxy`) that can cut every connection.

### Delay after a reconnect (plain repro `Stall`)

One subscription, nothing happening on it. The connection is cut for 300 ms, the client reconnects and reactivates the same session, and 2 s later the server fires one event (or writes one monitored variable). The time until the client sees it:

| Run | Trials | Time to delivery |
|---|---|---|
| 1.1.8, event, no cut | 5 | 62 to 153 ms |
| 1.1.8, event, cut | 6 | 20,336 to 21,569 ms, all 6 |
| 1.1.8, data change, cut | 3 | 20,486 to 21,094 ms |
| 1.1.8, event, cut, publishing interval 1000 ms (the client default) | 3 | 11,019, 20,874 and 21,050 ms |
| 1.2.0-RC4, event, cut | 4 | 20,040 to 20,321 ms |
| 1.1.8, event, cut lasting 35 s | 2 | 17 to 81 ms |
| 1.1.8, event fired 30 s after the reconnect instead of 2 s | 2 | 47 to 104 ms |
| 1.1.8 patched, event, cut | 6 | 70 to 102 ms |
| 1.1.8 patched, data change, cut | 3 | 992 to 1,030 ms |
| 1.1.8 patched, event, cut, publishing interval 1000 ms | 3 | 30 to 1,015 ms |

The notification is not lost: it arrives late. Nothing tells the application it is late, apart from the watchdog callback that fired in most of the 20 s trials.

The patched data change and 1000 ms interval runs take up to about 1 s, which matches the 1000 ms sampling and publishing intervals in use. A no-cut baseline for those two was not run.

### One run in the logs

`Stall -Dtrials=1` with debug logging for the subscription packages (seconds of the minute, package prefixes shortened, unrelated lines removed):

```
54.339 server PublishQueue    Queued PublishRequest requestHandle=5, size=2
54.445 server PublishQueue    Queued PublishRequest requestHandle=8, size=2
57.511 client PublishingManager  Publish service failure (requestHandle=5): Bad_ConnectionClosed
57.511 client PublishingManager  Publish service failure (requestHandle=8): Bad_ConnectionClosed
58.515 client PublishingManager  Sending PublishRequest, requestHandle=12
58.515 client PublishingManager  Sending PublishRequest, requestHandle=13
58.518 server PublishQueue    Queued PublishRequest requestHandle=12, size=3
58.519 server PublishQueue    Queued PublishRequest requestHandle=13, size=4
00.597 server Subscription    returning 0 DataChangeNotification(s) and 1 EventNotificationList(s) sequenceNumber=1
10.753 server Subscription    returned keep-alive NotificationMessage sequenceNumber=2
20.936 server Subscription    returned keep-alive NotificationMessage sequenceNumber=2
20.937 client PublishingManager  Received PublishResponse, requestHandle=12, sequenceNumber=2
```

The client has given up on requests 5 and 8. The server has not: they are still first in its queue when 12 and 13 arrive. The event answers request 5 on the closed channel. Ten seconds later (the default keep-alive target) a keep-alive answers request 8, also into the closed channel. The next keep-alive finally reaches request 12, its sequence number shows the gap, and the client fetches the event with Republish.

### Repeated cuts under load: events lost for good (medium)

`Events`: 8 server threads fire 6,000 events each into one event item with a queue of 65,535, and the connection is cut every 1.5 s (7 cuts). 48,020 events fired in each run, none delivered twice or out of order within its thread.

| 1.1.8 run | Received | Missing | `onNotificationDataLost` calls | "No Session in hand" warnings |
|---|---|---|---|---|
| 1 | 45,019 | 3,001 | 3 | 3 |
| 2 | 46,101 | 1,919 | 2 | 2 |
| 3 | 47,011 | 1,009 | 1 | 1 |
| 4 | 48,020 | 0 | 0 | 0 |
| 5 | 48,020 | 0 | 0 | 0 |

The warning is `No Session in hand to repair the gap on; treating it as lost data`. The client is told, through the callback, so this is not silent. With the patch below, 1 of 5 further runs still lost 2,013 events with 2 such warnings: the patch is for the delay, not for this.

In the patched series run before that one, another run lost 811 events with 1 callback and no such warning. That path was not identified.

## Cause

Delay, confirmed by patch. `SubscriptionManager.publish` puts each Publish request into the session's `PublishQueue`. When the connection drops, nothing removes them. `SessionManager.activateSession` moves the session to the new secure channel with `session.setSecureChannelId(...)` and leaves the queue as it is. `PublishQueue.poll` discards a request only once its `timeoutHint` has passed (30 s here, which is why a 35 s outage shows no delay). With one subscription the client keeps 2 requests outstanding, so up to 2 dead requests sit in front of the live ones, and each swallows one notification or keep-alive. The trials near 11 s fit one dead request instead of two; they were not traced.

[`patch/drop_old_channel.py`](../probes/milo/patch/drop_old_channel.py) answers the queued requests with `Bad_SecureChannelClosed` when `ActivateSession` moves the session to a new channel. It exists to confirm the cause and was not tested against Milo's own test suite. OPC 10000-4 5.7.3.1 says: "Once the Server accepts the new SecureChannel it shall reject requests sent via the old SecureChannel." Whether that sentence is meant to cover requests already queued is a reading, not something checked with the OPC Foundation.

Loss, read in the source and matched against the warning. `PublishingManager.republishMissingNotificationMessages` uses only a session that is available at that instant. If a gap is processed while the connection is down again, it calls `notifyNotificationDataLost()` and moves on. The comment there says this is deliberate, so that a parked repair cannot block reconnect recovery. The server keeps up to 1,024 messages per subscription for Republish; that it still held the lost ones was not measured. The same code is on `main`.

## Upstream search

Issue and PR searches on `eclipse-milo/milo` for publish requests and secure channel after reconnect, a stale publish queue, `Bad_SecureChannelClosed` with publish, delayed notifications after reconnect, and the warning text found no report of either. Related: PR [#1823](https://github.com/eclipse-milo/milo/pull/1823) (client publish and recovery hardening, where the republish rule comes from), PR [#2174](https://github.com/eclipse-milo/milo/pull/2174) (bounds the queue at 100 requests by default, which does not evict 2 dead ones). `PublishQueue` and `SessionManager` on `main` (read at `cec9e3461`, 2026-12-01) still keep the queue across a channel change; `main` was read, not built. 1.2.0-RC4 was run. Nothing has been filed upstream.

Reported upstream on 2026-12-07 as [eclipse-milo/milo#2401](https://github.com/eclipse-milo/milo/issues/2401), see [the upstream reports list](../upstream-reports.md).

## What held

- 8 threads firing 2,000 events each, no cuts: 16,020 of 16,020 delivered once, in per-thread order. At full speed (20,000 each): 160,020 of 160,020.
- 20 cuts 700 ms apart under load: 48,020 of 48,020.
- `EventFireTest`: 1,600 events from 8 threads, all once. `MonitoringModeTest`: 20 switches between Disabled and Reporting while events fired, and the item still reported afterwards. `SharedClientTest`: 400 write and read-back pairs and 50 subscriptions created and deleted through one shared client.

## async-test-lib

The reconnect findings come from the plain repros. `ReconnectTest` then ran both under `@AsyncTest(detectAll = true)`, to see whether any detector names them:

| `ReconnectTest` method | Default agent options | `fields=true;collections=true` |
|---|---|---|
| `eventAfterAReconnectArrivesWithinFiveSeconds` | fails by its own assertion, 22,094 ms | fails by its own assertion, 19,266 ms |
| `repeatedCutsUnderLoadLoseNothing` | passes: this run lost nothing (42,000 of 42,000) | out of its 200 s budget before the assertion |

No report in either run names the publish queue or the repair path. What was reported: the per-event node fields below, and under `fields=true` an AtomicNonAtomicUpdateDetector prompt on an unnamed atomic (not traced) and LivelockDetector on the timeout. Neither finding is detected, so support was requested in [#1948](https://github.com/PIsberg/async-test-lib/issues/1948) (delay) and [#1949](https://github.com/PIsberg/async-test-lib/issues/1949) (loss).

Since #1948, `AsyncAssert.assertDeliveryRecovers` with a `LoopbackLink` catches the delay as a ready-made check: [regressions/milo](../regressions/milo) fails it on 1.1.8 (10,135 to 10,251 ms after the cut, 118 to 161 ms before it, 6 of 6 runs) and passes its twin, a new session after the cut. That build measures about 10 s rather than this page's 20 s: one dead request in front instead of two, as in the 11 s trials above, not traced.

The other three test classes, run without `ReconnectTest`:

| Run | Result | `EventFireTest` time |
|---|---|---|
| agent off | 3 of 3 pass | 10.1 and 11.5 s |
| agent, default options | 3 of 3 pass, AtomicityValidator prompts | 21.5, 28.5 and 41.8 s |
| `fields=true;collections=true` | `EventFireTest` out of its 120 s budget after 81 of 200 rounds, other 2 pass | over 120 s |
| same, `detectAll = true` | `EventFireTest` (39 of 200 rounds) and `MonitoringModeTest` (94 of 100) out of budget | over 120 s |

- Default options: AtomicityValidator reports "unordered writes" and compound access on fields of `BaseEventTypeNode`, `UaNode` and `UaVariableNode` across 8 threads. Every event is a new node built and used by one thread, so these are the false report of [#1871](https://github.com/PIsberg/async-test-lib/issues/1871), here on a second library. With `fields=true` no `org.eclipse.milo.opcua` field is reported; what remains is `LocalCache$StrongAccessEntry.accessTime` in the shaded Guava cache.
- Cost: `MonitoringModeTest` takes 1.9 to 2.0 s with the agent off, 3.5 to 10.1 s with it, and 113.6 s with `fields=true;collections=true`. Other work was possibly running on the machine; treat the ratios as rough.
- `detectAll`: SharedCollectionDetector reports one `ArrayList` written by 1 thread and read by 8 (not traced to its source). On the tests that ran out of budget, LivelockDetector lists the workers as "changing state without making progress" while the failure message says the run was making progress and the last round had 82 ms left. Both are prompts on a run that had already failed or on an untraced instance; no new library issue was filed.

## Running it

From `async-findings/probes/milo`, JDK 21:

```bash
mvn -B compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
J="$JAVA_HOME/bin/java"; CP="target/classes;$(cat target/cp.txt)"
"$J" -cp "$CP" com.example.Stall -Dtrials=6        # -D options go before the class name
"$J" -cp "$CP" com.example.Events -Devents=6000 -Dcut=1500
mvn -B test -Dprobe.agent=     # agent off
mvn -B test                    # agent, default options; ReconnectTest fails on 1.1.8 and takes about 3 minutes
```

The patch needs the `sdk-server` 1.1.8 sources jar extracted into a directory: run `python -I patch/drop_old_channel.py <dir>`, compile `SessionManager.java` and `PublishQueue.java` from it against `target/cp.txt`, and put the output first on the class path. For 1.2.0-RC4, copy the probe, run `python -I patch/milo12.py <copy>/src/main/java/com/example/Opc.java` and build with `-Dmilo.version=1.2.0-RC4`.

## Not verified

- Real network failures. The cuts close both TCP connections at once; a link that goes quiet without closing was not simulated.
- Security modes other than None, other server or client stacks against this one, and more than one subscription per session. More subscriptions mean more outstanding requests; the effect on the delay was not measured.
- Session transfer after the session itself expired.
